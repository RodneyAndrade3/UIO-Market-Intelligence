use super::*;
const PROJECT: &str = "https://project.example.test";
const STATE: &str = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

fn authorize(provider: &str) -> String {
    let mut input = Url::parse(&format!("{PROJECT}/auth/v1/authorize")).unwrap();
    input
        .query_pairs_mut()
        .append_pair("provider", provider)
        .append_pair("redirect_to", &callback(STATE))
        .append_pair("code_challenge", &"A".repeat(43))
        .append_pair("code_challenge_method", "s256");
    if provider == "azure" {
        input.query_pairs_mut().append_pair("scopes", "email");
    }
    input.into()
}

#[test]
fn validates_webview_and_build_origin() {
    let local_url = Url::parse("https://tauri.localhost/").unwrap();
    assert!(local("main", &local_url));
    assert!(!local("other", &local_url));
    for url in [
        "http://tauri.localhost",
        "https://tauri.localhost.example.test",
        "https://tauri.localhost:444",
    ] {
        assert!(!local("main", &Url::parse(url).unwrap()));
    }
    for invalid in [
        "",
        "http://project.example.test",
        "https://project.example.test/another",
        "https://user@project.example.test",
    ] {
        assert!(authorization(invalid, &authorize("google"), STATE).is_none());
    }
}

#[test]
fn accepts_only_expected_pkce_parameters() {
    for provider in ["google", "azure"] {
        let input = authorize(provider);
        assert_eq!(
            authorization(PROJECT, &input, STATE).unwrap().as_str(),
            input
        );
    }
    let google = authorize("google");
    let azure = authorize("azure");
    for invalid in [
        authorize("github"),
        google.replace("project.example.test", "project.example.test.evil.test"),
        google.replace("authorize", "authorize/../authorize"),
        google.replace("43821", "43822"),
        google.replace("s256", "plain"),
        google.replace(&"A".repeat(43), "abc"),
        google.replace(STATE, &"1".repeat(64)),
        google.replace(STATE, &STATE.to_uppercase()),
        format!("{google}&provider=azure"),
        format!("{google}&scopes=email"),
        format!("{google}#fragment"),
        format!("{google}&extra=one"),
        azure.replace("&scopes=email", ""),
        azure.replace("email", "profile"),
    ] {
        assert!(authorization(PROJECT, &invalid, STATE).is_none());
    }
    let uppercase = STATE.to_uppercase();
    assert!(authorization(PROJECT, &google.replace(STATE, &uppercase), &uppercase).is_none());
}

fn request(query: &str) -> String {
    format!("GET {PATH}?{query} HTTP/1.1\r\nHost: {HOST}\r\n\r\n")
}

#[test]
fn host_path_state_and_response_are_unambiguous() {
    let valid = request(&format!("code=grant-id&state={STATE}"));
    assert_eq!(
        parse_request(&valid, STATE).unwrap(),
        format!("{}&code=grant-id", callback(STATE))
    );
    for input in [
        valid.replace(HOST, "localhost:43821"),
        valid.replace(PATH, "/access/other"),
        valid.replace("GET ", "POST "),
        valid.replace(STATE, "wrong"),
        valid.replace("Host:", "Different:"),
        valid.replace("Host:", &format!("Host: {HOST}\r\nHost:")),
        valid.replace("code=", "error=denied&code="),
        valid.replace("code=", "code=first&code="),
        valid.replace("state=", "state=another&state="),
        valid.replace("grant-id", ""),
        valid.replace("grant-id", "grant-id#access_token=x"),
        valid.replace("grant-id", "grant-id&access_token=x"),
    ] {
        assert!(parse_request(&input, STATE).is_none());
    }
    let denied = request(&format!(
        "state={STATE}&error=cancelled&error_description=private"
    ));
    assert_eq!(
        parse_request(&denied, STATE).unwrap(),
        format!("{}&error=access_denied", callback(STATE))
    );
}

#[test]
fn listener_ignores_invalid_requests_before_one_valid_return() {
    let listener = TcpListener::bind("127.0.0.1:0").unwrap();
    let addr = listener.local_addr().unwrap();
    let worker = thread::spawn(move || {
        listen(
            listener,
            STATE,
            &AtomicBool::new(false),
            Instant::now() + Duration::from_secs(5),
        )
    });
    let send = |query: &str| {
        let mut socket = TcpStream::connect(addr).unwrap();
        socket
            .set_read_timeout(Some(Duration::from_secs(3)))
            .unwrap();
        let request = request(query);
        let (first, last) = request
            .as_bytes()
            .split_at(request.find("Host:").unwrap() + 2);
        socket.write_all(first).unwrap();
        thread::sleep(Duration::from_millis(100));
        socket.write_all(last).unwrap();
        let mut response = String::new();
        socket.read_to_string(&mut response).unwrap();
        assert!(!response.contains(STATE) && !response.contains("grant-id"));
        response
    };
    assert!(send("state=unknown&code=grant-id").starts_with("HTTP/1.1 400"));
    assert!(send(&format!("state={STATE}&code=grant-id")).starts_with("HTTP/1.1 200"));
    assert_eq!(
        worker.join().unwrap().unwrap(),
        format!("{}&code=grant-id", callback(STATE))
    );
    assert!(TcpListener::bind(addr).is_ok());
}

#[test]
fn concurrent_attempts_cancellation_and_expiry_fail_closed() {
    let pending = Pending::default();
    let stop = pending.begin().unwrap();
    assert!(pending.begin().is_err());
    pending.cancel().unwrap();
    let listener = || TcpListener::bind("127.0.0.1:0").unwrap();
    assert_eq!(
        listen(listener(), STATE, &stop, Instant::now() + LIMIT),
        Err(CANCELLED)
    );
    assert_eq!(
        listen(listener(), STATE, &AtomicBool::new(false), Instant::now()),
        Err(CANCELLED)
    );
}
