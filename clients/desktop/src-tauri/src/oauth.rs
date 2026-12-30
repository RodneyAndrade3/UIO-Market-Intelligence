use std::{
    collections::BTreeMap,
    io::{Read, Write},
    net::{TcpListener, TcpStream},
    sync::{
        atomic::{AtomicBool, Ordering},
        Arc, Mutex,
    },
    thread,
    time::{Duration, Instant},
};
use tauri::{Url, WebviewWindow};

const HOST: &str = "127.0.0.1:43821";
const PATH: &str = "/access/windows";
const FAILURE: &str = "OAuth unavailable";
const CANCELLED: &str = "OAuth cancelled";
const LIMIT: Duration = Duration::from_secs(300);

#[derive(Default)]
pub struct Pending(Mutex<Option<Arc<AtomicBool>>>);

impl Pending {
    fn begin(&self) -> Result<Arc<AtomicBool>, &'static str> {
        let mut slot = self.0.lock().map_err(|_| FAILURE)?;
        if slot.is_some() {
            return Err("OAuth in progress");
        }
        let cancel = Arc::new(AtomicBool::new(false));
        *slot = Some(cancel.clone());
        Ok(cancel)
    }

    fn cancel(&self) -> Result<(), &'static str> {
        if let Some(cancel) = self.0.lock().map_err(|_| FAILURE)?.as_ref() {
            cancel.store(true, Ordering::Release);
        }
        Ok(())
    }
}

fn local(label: &str, url: &Url) -> bool {
    label == "main"
        && url.origin().ascii_serialization() == "https://tauri.localhost"
        && url.username().is_empty()
        && url.password().is_none()
}

fn require_main(window: &WebviewWindow) -> Result<(), &'static str> {
    if local(window.label(), &window.url().map_err(|_| FAILURE)?) {
        Ok(())
    } else {
        Err(FAILURE)
    }
}

fn callback(state: &str) -> String {
    format!("http://{HOST}{PATH}?state={state}")
}

// Build a fresh URL from the exact SDK parameters. No untrusted browser arguments.
fn authorization(origin: &str, input: &str, state: &str) -> Option<Url> {
    let origin = origin.strip_suffix('/').unwrap_or(origin);
    if input.len() > 4096
        || !input.is_ascii()
        || input.bytes().any(|b| b.is_ascii_control())
        || !origin.starts_with("https://")
        || Url::parse(origin).ok()?.origin().ascii_serialization() != origin
        || state.len() != 64
        || !state
            .bytes()
            .all(|c| c.is_ascii_hexdigit() && !c.is_ascii_uppercase())
    {
        return None;
    }
    let endpoint = format!("{origin}/auth/v1/authorize");
    if !input.starts_with(&format!("{endpoint}?")) || input.contains('#') {
        return None;
    }
    let mut params = BTreeMap::new();
    let parsed = Url::parse(input).ok()?;
    for (key, value) in parsed.query_pairs() {
        if params.insert(key, value).is_some() {
            return None;
        }
    }
    let provider = params.remove("provider")?;
    if provider == "azure" {
        if params.remove("scopes")? != "email" {
            return None;
        }
    } else if provider != "google" {
        return None;
    }
    let challenge = params.remove("code_challenge")?;
    if challenge.len() != 43
        || !challenge
            .bytes()
            .all(|c| c.is_ascii_alphanumeric() || c == b'-' || c == b'_')
        || !params
            .remove("code_challenge_method")?
            .eq_ignore_ascii_case("s256")
        || params.remove("redirect_to")? != callback(state)
        || !params.is_empty()
    {
        return None;
    }
    let mut url = Url::parse(&endpoint).ok()?;
    url.query_pairs_mut()
        .append_pair("provider", &provider)
        .append_pair("redirect_to", &callback(state))
        .append_pair("code_challenge", &challenge)
        .append_pair("code_challenge_method", "s256");
    if provider == "azure" {
        url.query_pairs_mut().append_pair("scopes", "email");
    }
    Some(url)
}

#[cfg(windows)]
fn open_browser(url: &Url) -> Result<(), &'static str> {
    use std::ptr::null;
    use windows_sys::Win32::UI::{Shell::ShellExecuteW, WindowsAndMessaging::SW_SHOWNORMAL};
    let target: Vec<u16> = url.as_str().encode_utf16().chain([0]).collect();
    // SAFETY: the canonical HTTPS URL is NUL-terminated and live for this call.
    // No command interpreter, executable path or additional arguments are supplied.
    let result = unsafe {
        ShellExecuteW(
            std::ptr::null_mut(),
            windows_sys::w!("open"),
            target.as_ptr(),
            null(),
            null(),
            SW_SHOWNORMAL,
        )
    };
    if (result as isize) > 32 {
        Ok(())
    } else {
        Err(FAILURE)
    }
}

#[cfg(not(windows))]
fn open_browser(_: &Url) -> Result<(), &'static str> {
    Err(FAILURE)
}

fn parse_request(request: &str, expected: &str) -> Option<String> {
    let mut lines = request.strip_suffix("\r\n\r\n")?.split("\r\n");
    let target = lines
        .next()?
        .strip_prefix("GET ")?
        .strip_suffix(" HTTP/1.1")?;
    let (path, query) = target.split_once('?')?;
    if path != PATH || !target.bytes().all(|c| c.is_ascii_graphic() && c != b'#') {
        return None;
    }
    let mut host = false;
    for line in lines {
        let (name, value) = line.split_once(':')?;
        if name.is_empty()
            || !name.bytes().all(|c| c.is_ascii_alphanumeric() || c == b'-')
            || name.eq_ignore_ascii_case("transfer-encoding")
            || name.eq_ignore_ascii_case("content-length")
        {
            return None;
        }
        if name.eq_ignore_ascii_case("host") {
            if host || value.trim() != HOST {
                return None;
            }
            host = true;
        }
    }
    if !host {
        return None;
    }
    let mut params = BTreeMap::new();
    for pair in query.split('&') {
        let (key, value) = pair.split_once('=')?;
        if params.insert(key, value).is_some() {
            return None;
        }
    }
    if params.remove("state")? != expected {
        return None;
    }
    let mut result = Url::parse(&callback(expected)).ok()?;
    if let Some(code) = params.remove("code") {
        if !params.is_empty()
            || code.is_empty()
            || code.len() > 4096
            || !code
                .bytes()
                .all(|b| b.is_ascii_alphanumeric() || b"-_.~".contains(&b))
        {
            return None;
        }
        result.query_pairs_mut().append_pair("code", code);
    } else {
        if params.remove("error")?.is_empty()
            || !params
                .keys()
                .all(|key| matches!(*key, "error_description" | "error_code"))
        {
            return None;
        }
        result
            .query_pairs_mut()
            .append_pair("error", "access_denied");
    }
    Some(result.into())
}

fn read_request(
    socket: &mut TcpStream,
    state: &str,
    cancel: &AtomicBool,
    deadline: Instant,
) -> Option<String> {
    // Winsock may inherit the nonblocking listener mode on accepted connections.
    socket.set_nonblocking(false).ok()?;
    socket
        .set_read_timeout(Some(Duration::from_millis(300)))
        .ok()?;
    let mut bytes = [0; 8192];
    let mut total = 0;
    let until = deadline.min(Instant::now() + Duration::from_secs(2));
    while Instant::now() < until && !cancel.load(Ordering::Acquire) {
        let count = socket.read(&mut bytes[total..]).ok()?;
        if count == 0 {
            break;
        }
        total += count;
        if bytes[..total].windows(4).any(|v| v == b"\r\n\r\n") {
            return parse_request(std::str::from_utf8(&bytes[..total]).ok()?, state);
        }
    }
    None
}

fn listen(
    listener: TcpListener,
    state: &str,
    cancel: &AtomicBool,
    deadline: Instant,
) -> Result<String, &'static str> {
    listener.set_nonblocking(true).map_err(|_| FAILURE)?;
    while Instant::now() < deadline && !cancel.load(Ordering::Acquire) {
        match listener.accept() {
            Ok((mut stream, remote)) if remote.ip().is_loopback() => {
                let response = read_request(&mut stream, state, cancel, deadline);
                let (status, message) = if response.is_some() {
                    (
                        "200 OK",
                        "Vuelve a UIO Market Intelligence. Puedes cerrar esta ventana.",
                    )
                } else {
                    ("400 Bad Request", "Solicitud no valida.")
                };
                if stream
                    .set_write_timeout(Some(Duration::from_millis(300)))
                    .is_ok()
                {
                    let _ = write!(stream, "HTTP/1.1 {status}\r\nCache-Control: no-store\r\nReferrer-Policy: no-referrer\r\nContent-Type: text/plain; charset=utf-8\r\nConnection: close\r\n\r\n{message}");
                }
                if let Some(url) = response {
                    if Instant::now() < deadline && !cancel.load(Ordering::Acquire) {
                        return Ok(url);
                    }
                }
            }
            Ok(_) => continue,
            Err(error) if error.kind() == std::io::ErrorKind::WouldBlock => {
                thread::sleep(Duration::from_millis(40))
            }
            Err(_) => return Err(FAILURE),
        }
    }
    Err(CANCELLED)
}

#[tauri::command]
pub async fn oauth_open(
    window: WebviewWindow,
    pending: tauri::State<'_, Pending>,
    url: String,
    state: String,
) -> Result<BTreeMap<&'static str, String>, &'static str> {
    require_main(&window)?;
    let url = authorization(option_env!("VITE_SUPABASE_URL").unwrap_or(""), &url, &state)
        .ok_or(FAILURE)?;
    let cancel = pending.begin()?;
    let result = tauri::async_runtime::spawn_blocking(move || {
        let listener = TcpListener::bind(HOST).map_err(|_| FAILURE)?;
        let deadline = Instant::now() + LIMIT;
        if cancel.load(Ordering::Acquire) {
            return Err(CANCELLED);
        }
        open_browser(&url)?;
        listen(listener, &state, &cancel, deadline)
    })
    .await;
    let mut slot = pending.0.lock().map_err(|_| FAILURE)?;
    if slot
        .take()
        .is_none_or(|cancel| cancel.load(Ordering::Acquire))
    {
        return Err(CANCELLED);
    }
    let callback_url = result.map_err(|_| FAILURE)??;
    Ok(BTreeMap::from([("callbackUrl", callback_url)]))
}

#[tauri::command]
pub fn oauth_cancel(
    window: WebviewWindow,
    pending: tauri::State<'_, Pending>,
) -> Result<(), &'static str> {
    require_main(&window)?;
    pending.cancel()
}

#[cfg(test)]
mod tests;
