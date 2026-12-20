#![cfg_attr(not(debug_assertions), windows_subsystem = "windows")]

mod oauth;

fn main() {
    let mut app = tauri::Builder::default();
    if option_env!("VITE_NATIVE_OAUTH") == Some("true") {
        app = app.manage(oauth::Pending::default())
            .append_invoke_initialization_script(r#"
                ;if (window === window.top && location.origin === 'https://tauri.localhost') {
                    const invoke = (cmd, args) => {
                        if (cmd !== 'oauth_open' && cmd !== 'oauth_cancel') return Promise.reject('Unavailable');
                        return window.__TAURI_INTERNALS__.invoke(cmd, args);
                    };
                    Object.defineProperty(window, '__TAURI__', {value: Object.freeze({core: Object.freeze({invoke})})});
                }
            "#)
            .invoke_handler(tauri::generate_handler![oauth::oauth_open, oauth::oauth_cancel]);
    }
    app.run(tauri::generate_context!())
        .expect("failed to start UIO Market Intelligence");
}
