use base64::Engine;
use futures_util::{SinkExt, StreamExt};
use reqwest::header::{AUTHORIZATION, CONTENT_TYPE};
use reqwest::multipart::{Form, Part};
use reqwest::Method;
use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::fs;
use std::path::Path;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::Mutex;
use std::time::Duration;
use tauri::{AppHandle, Emitter};
use tokio::sync::oneshot;
use tokio_tungstenite::tungstenite::client::IntoClientRequest;
use tokio_tungstenite::tungstenite::http::HeaderValue;
use tokio_tungstenite::tungstenite::Message;
use url::Url;

use crate::security::validate_safe_user_path;

/// Maximum local file or decoded upload payload accepted by the desktop host (22 MiB,
/// matching the bridge's 20 MiB upload default plus framing headroom).
pub const MAX_UPLOAD_BYTES: u64 = 22 * 1024 * 1024;

/// Maximum HTTP response body buffered into memory from the bridge (32 MiB).
pub const MAX_HTTP_RESPONSE_BYTES: usize = 32 * 1024 * 1024;

#[derive(Debug, Clone, Deserialize)]
pub struct BridgeHttpRequest {
    pub method: String,
    pub url: String,
    #[serde(default)]
    pub token: String,
    pub body: Option<String>,
    pub content_type: Option<String>,
    pub bypass_proxy: Option<bool>,
}

#[derive(Debug, Clone, Serialize)]
pub struct BridgeHttpResponse {
    pub status: u16,
    pub body: String,
    pub content_type: String,
}

#[derive(Debug, Clone, Deserialize)]
pub struct BridgeUploadRequest {
    pub url: String,
    #[serde(default)]
    pub token: String,
    pub file_path: Option<String>,
    pub file_name: Option<String>,
    pub mime_type: Option<String>,
    pub base64_data: Option<String>,
    pub bypass_proxy: Option<bool>,
}

#[derive(Debug, Clone, Serialize)]
pub struct BridgeUploadResponse {
    pub status: u16,
    pub body: String,
}

#[derive(Debug, Clone, Deserialize)]
pub struct BridgeWsConnectRequest {
    pub server_id: String,
    pub ws_url: String,
    #[serde(default)]
    pub token: String,
    #[allow(dead_code)]
    pub bypass_proxy: Option<bool>,
}

#[derive(Debug, Clone, Serialize)]
pub struct BridgeWsEventPayload {
    pub server_id: String,
    pub data: String,
}

#[derive(Debug, Clone, Serialize)]
pub struct BridgeWsStatePayload {
    pub server_id: String,
    pub state: String,
    pub error: Option<String>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub code: Option<u16>,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub reason: Option<String>,
}

pub struct HttpClients {
    direct: reqwest::Client,
}

impl HttpClients {
    pub fn new() -> Self {
        // Remote control traffic (both local loopback and LAN/Tailscale bridges) MUST ALWAYS
        // connect directly without going through Windows system HTTP proxy or WebView2 proxy.
        let direct = reqwest::Client::builder()
            .no_proxy()
            .tcp_nodelay(true)
            .tcp_keepalive(Duration::from_secs(30))
            .connect_timeout(Duration::from_secs(10))
            .timeout(Duration::from_secs(120))
            .build()
            .expect("failed to build direct reqwest client");
        Self { direct }
    }

    pub fn client(&self, _bypass_proxy: bool) -> &reqwest::Client {
        &self.direct
    }
}

pub async fn execute_http_request(
    clients: &HttpClients,
    req: BridgeHttpRequest,
) -> Result<BridgeHttpResponse, String> {
    let parsed_url = Url::parse(req.url.trim())
        .map_err(|e| format!("Invalid bridge HTTP URL {:?}: {e}", req.url))?;
    match parsed_url.scheme() {
        "http" | "https" => {}
        other => return Err(format!("Unsupported URL scheme {other:?}")),
    }

    let method = Method::from_bytes(req.method.trim().to_ascii_uppercase().as_bytes())
        .map_err(|_| format!("Invalid HTTP method {:?}", req.method))?;

    let bypass_proxy = req.bypass_proxy.unwrap_or(true);
    let mut builder = clients.client(bypass_proxy).request(method, parsed_url);

    let token = req.token.trim();
    if !token.is_empty() {
        builder = builder.header(AUTHORIZATION, format!("Bearer {token}"));
    }

    if let Some(body) = req.body {
        let ct = req
            .content_type
            .as_deref()
            .map(str::trim)
            .filter(|s| !s.is_empty())
            .unwrap_or("application/json");
        builder = builder.header(CONTENT_TYPE, ct).body(body);
    } else if let Some(ct) = req.content_type.as_deref().map(str::trim).filter(|s| !s.is_empty()) {
        builder = builder.header(CONTENT_TYPE, ct);
    }

    let resp = builder
        .send()
        .await
        .map_err(|e| format!("Bridge HTTP request failed: {e}"))?;

    let status = resp.status().as_u16();
    let content_type = resp
        .headers()
        .get(CONTENT_TYPE)
        .and_then(|v| v.to_str().ok())
        .unwrap_or("")
        .to_string();

    let raw_bytes = read_bounded_response_bytes(resp, MAX_HTTP_RESPONSE_BYTES).await?;

    // If binary (e.g. downloaded image attachment), return base64; otherwise UTF-8 text.
    let is_binary_ct = content_type.starts_with("image/")
        || content_type.starts_with("application/octet-stream")
        || content_type.starts_with("application/pdf");

    let body = if is_binary_ct {
        base64::engine::general_purpose::STANDARD.encode(&raw_bytes)
    } else {
        match String::from_utf8(raw_bytes) {
            Ok(s) => s,
            Err(err) => base64::engine::general_purpose::STANDARD.encode(err.into_bytes()),
        }
    };

    Ok(BridgeHttpResponse {
        status,
        body,
        content_type,
    })
}

pub async fn execute_upload_file(
    clients: &HttpClients,
    req: BridgeUploadRequest,
) -> Result<BridgeUploadResponse, String> {
    let parsed_url = Url::parse(req.url.trim())
        .map_err(|e| format!("Invalid upload URL {:?}: {e}", req.url))?;
    match parsed_url.scheme() {
        "http" | "https" => {}
        other => return Err(format!("Unsupported upload URL scheme {other:?}")),
    }

    let (bytes, inferred_name) = if let Some(ref raw_path) = req.file_path {
        let safe_path = validate_safe_user_path(raw_path)?;
        let path_for_read = safe_path.clone();
        let data = tokio::task::spawn_blocking(move || {
            read_bounded_file(&path_for_read, MAX_UPLOAD_BYTES)
        })
        .await
        .map_err(|e| format!("Upload file read task failed: {e}"))??;
        let fname = safe_path
            .file_name()
            .and_then(|n| n.to_str())
            .unwrap_or("attachment.bin")
            .to_string();
        (data, fname)
    } else if let Some(ref b64) = req.base64_data {
        let trimmed_b64 = strip_data_url_prefix(b64).trim();
        let max_b64_len = (MAX_UPLOAD_BYTES as usize).div_ceil(3).saturating_mul(4);
        if trimmed_b64.len() > max_b64_len {
            return Err(format!(
                "Base64 upload payload exceeds maximum allowed upload size of {} bytes.",
                MAX_UPLOAD_BYTES
            ));
        }
        let data = base64::engine::general_purpose::STANDARD
            .decode(trimmed_b64)
            .map_err(|e| format!("Invalid base64 upload payload: {e}"))?;
        if data.len() as u64 > MAX_UPLOAD_BYTES {
            return Err(format!(
                "Upload payload exceeds maximum allowed upload size of {} bytes ({} bytes).",
                MAX_UPLOAD_BYTES,
                data.len()
            ));
        }
        (data, "upload.bin".to_string())
    } else {
        return Err("Upload requires either file_path or base64_data.".to_string());
    };

    let file_name = req
        .file_name
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .map(|s| {
            Path::new(s)
                .file_name()
                .and_then(|n| n.to_str())
                .unwrap_or("attachment.bin")
                .to_string()
        })
        .unwrap_or(inferred_name);

    let mut part = Part::bytes(bytes).file_name(file_name);
    if let Some(mime) = req
        .mime_type
        .as_deref()
        .map(str::trim)
        .filter(|s| !s.is_empty())
    {
        part = part
            .mime_str(mime)
            .map_err(|e| format!("Invalid MIME type {mime:?}: {e}"))?;
    }

    let form = Form::new().part("file", part);
    let bypass_proxy = req.bypass_proxy.unwrap_or(true);
    let mut builder = clients.client(bypass_proxy).post(parsed_url).multipart(form);

    let token = req.token.trim();
    if !token.is_empty() {
        builder = builder.header(AUTHORIZATION, format!("Bearer {token}"));
    }

    let resp = builder
        .send()
        .await
        .map_err(|e| format!("Bridge file upload failed: {e}"))?;
    let status = resp.status().as_u16();
    let raw_body = read_bounded_response_bytes(resp, MAX_HTTP_RESPONSE_BYTES).await?;
    let body = String::from_utf8_lossy(&raw_body).into_owned();

    Ok(BridgeUploadResponse { status, body })
}

fn read_bounded_file(path: &Path, max_bytes: u64) -> Result<Vec<u8>, String> {
    use std::io::Read;

    let file =
        fs::File::open(path).map_err(|e| format!("Failed to open file {}: {e}", path.display()))?;
    let meta = file
        .metadata()
        .map_err(|e| format!("Failed to inspect file {}: {e}", path.display()))?;
    if !meta.is_file() {
        return Err(format!(
            "Upload path is not a regular file: {}",
            path.display()
        ));
    }
    if meta.len() > max_bytes {
        return Err(format!(
            "File {} exceeds maximum allowed upload size of {} bytes ({} bytes).",
            path.display(),
            max_bytes,
            meta.len()
        ));
    }
    let cap = meta.len().min(max_bytes) as usize;
    let mut data = Vec::with_capacity(cap);
    file.take(max_bytes.saturating_add(1))
        .read_to_end(&mut data)
        .map_err(|e| format!("Failed to read file {}: {e}", path.display()))?;
    if data.len() as u64 > max_bytes {
        return Err(format!(
            "File {} grew beyond maximum allowed upload size of {} bytes while reading.",
            path.display(),
            max_bytes
        ));
    }
    Ok(data)
}

async fn read_bounded_response_bytes(
    mut resp: reqwest::Response,
    max_bytes: usize,
) -> Result<Vec<u8>, String> {
    if let Some(content_len) = resp.content_length() {
        if content_len > max_bytes as u64 {
            return Err(format!(
                "Bridge HTTP response body exceeds maximum allowed size of {} bytes (Content-Length: {} bytes).",
                max_bytes, content_len
            ));
        }
    }

    let initial_cap = resp
        .content_length()
        .map(|n| (n as usize).min(max_bytes))
        .unwrap_or(0);
    let mut buf = Vec::with_capacity(initial_cap);
    while let Some(chunk) = resp
        .chunk()
        .await
        .map_err(|e| format!("Failed reading bridge HTTP body: {e}"))?
    {
        let slice: &[u8] = &chunk;
        if buf.len().saturating_add(slice.len()) > max_bytes {
            return Err(format!(
                "Bridge HTTP response body exceeds maximum allowed size of {} bytes.",
                max_bytes
            ));
        }
        buf.extend_from_slice(slice);
    }
    Ok(buf)
}

fn strip_data_url_prefix(raw: &str) -> &str {
    if let Some(rest) = raw.strip_prefix("data:") {
        if let Some((_, payload)) = rest.split_once(",") {
            return payload;
        }
    }
    raw
}

struct ActiveWsConnection {
    generation: u64,
    cancel_tx: Option<oneshot::Sender<()>>,
}

pub struct WsManager {
    next_gen: AtomicU64,
    conns: Mutex<HashMap<String, ActiveWsConnection>>,
}

impl WsManager {
    pub fn new() -> Self {
        Self {
            next_gen: AtomicU64::new(1),
            conns: Mutex::new(HashMap::new()),
        }
    }

    pub fn connect(
        self: &std::sync::Arc<Self>,
        app: AppHandle,
        req: BridgeWsConnectRequest,
    ) -> Result<(), String> {
        let server_id = req.server_id.trim().to_string();
        if server_id.is_empty() {
            return Err("server_id must not be empty.".to_string());
        }
        let ws_url = req.ws_url.trim().to_string();
        let parsed = Url::parse(&ws_url).map_err(|e| format!("Invalid ws_url {ws_url:?}: {e}"))?;
        match parsed.scheme() {
            "ws" | "wss" => {}
            other => return Err(format!("Unsupported WebSocket scheme {other:?}")),
        }

        let (generation, mut cancel_rx) = self.register_connection(&server_id);

        let manager = std::sync::Arc::clone(self);
        let token = req.token.trim().to_string();

        tauri::async_runtime::spawn(async move {
            if !manager.emit_ws_state_if_current(&app, &server_id, generation, "connecting", None) {
                return;
            }

            let mut client_req = match ws_url.as_str().into_client_request() {
                Ok(r) => r,
                Err(err) => {
                    manager.finish_and_run_if_current(&server_id, generation, || {
                        emit_ws_state(
                            &app,
                            &server_id,
                            "error",
                            Some(format!("Invalid WS request: {err}")),
                        );
                    });
                    return;
                }
            };

            if !token.is_empty() {
                match HeaderValue::from_str(&format!("Bearer {token}")) {
                    Ok(val) => {
                        client_req.headers_mut().insert("Authorization", val);
                    }
                    Err(_) => {
                        manager.finish_and_run_if_current(&server_id, generation, || {
                            emit_ws_state(
                                &app,
                                &server_id,
                                "error",
                                Some("Invalid WebSocket Authorization header.".to_string()),
                            );
                        });
                        return;
                    }
                }
            }

            // Direct TCP/TLS WebSocket connect with TCP_NODELAY enabled (disable_nagle=true) —
            // bypasses Windows HTTP system proxy for ultra-low-latency LAN & Tailscale streaming.
            let connect_fut = tokio_tungstenite::connect_async_with_config(client_req, None, true);
            let ws_stream = tokio::select! {
                biased;
                _ = &mut cancel_rx => {
                    return;
                }
                res = tokio::time::timeout(Duration::from_secs(15), connect_fut) => {
                    match res {
                        Ok(Ok((stream, _resp))) => stream,
                        Ok(Err(err)) => {
                            manager.finish_and_run_if_current(&server_id, generation, || {
                                emit_ws_state(&app, &server_id, "error", Some(format!("WebSocket connect failed: {err}")));
                            });
                            return;
                        }
                        Err(_) => {
                            manager.finish_and_run_if_current(&server_id, generation, || {
                                emit_ws_state(&app, &server_id, "error", Some("WebSocket connect timed out.".to_string()));
                            });
                            return;
                        }
                    }
                }
            };

            if !manager.emit_ws_state_if_current(&app, &server_id, generation, "connected", None) {
                return;
            }

            let (mut write, mut read) = ws_stream.split();
            let mut ping_interval = tokio::time::interval(Duration::from_secs(25));
            ping_interval.tick().await; // consume immediate first tick

            let mut close_error: Option<String> = None;
            let mut close_code: Option<u16> = None;
            let mut close_reason: Option<String> = None;

            loop {
                tokio::select! {
                    biased;
                    _ = &mut cancel_rx => {
                        let _ = write.send(Message::Close(None)).await;
                        break;
                    }
                    _ = ping_interval.tick() => {
                        if !manager.is_current(&server_id, generation) {
                            break;
                        }
                        if let Err(err) = write.send(Message::Ping(Vec::new().into())).await {
                            close_error = Some(format!("WebSocket ping failed: {err}"));
                            break;
                        }
                    }
                    maybe_msg = read.next() => {
                        match maybe_msg {
                            Some(Ok(Message::Text(text))) => {
                                if !manager.emit_ws_event_if_current(&app, &server_id, generation, text.to_string()) {
                                    break;
                                }
                            }
                            Some(Ok(Message::Ping(payload))) => {
                                if !manager.is_current(&server_id, generation) {
                                    break;
                                }
                                let _ = write.send(Message::Pong(payload)).await;
                            }
                            Some(Ok(Message::Pong(_))) => {}
                            Some(Ok(Message::Binary(bin))) => {
                                if let Ok(text) = String::from_utf8(bin.to_vec()) {
                                    if !manager.emit_ws_event_if_current(&app, &server_id, generation, text) {
                                        break;
                                    }
                                }
                            }
                            Some(Ok(msg @ Message::Close(_))) => {
                                if let Some((code, reason)) = extract_ws_close_info(&msg) {
                                    close_code = code;
                                    close_reason = reason;
                                }
                                break;
                            }
                            Some(Ok(Message::Frame(_))) => {}
                            Some(Err(err)) => {
                                close_error = Some(format!("WebSocket error: {err}"));
                                break;
                            }
                            None => {
                                break;
                            }
                        }
                    }
                }
            }

            manager.finish_and_run_if_current(&server_id, generation, || {
                if let Some(err) = close_error {
                    emit_ws_state(&app, &server_id, "error", Some(err));
                } else {
                    emit_ws_state_with_close(
                        &app,
                        &server_id,
                        "disconnected",
                        None,
                        close_code,
                        close_reason,
                    );
                }
            });
        });

        Ok(())
    }

    pub fn disconnect(&self, app: &AppHandle, server_id: &str) {
        let removed = {
            let mut map = self.conns.lock().expect("ws map poisoned");
            map.remove(server_id)
        };
        if let Some(mut conn) = removed {
            if let Some(tx) = conn.cancel_tx.take() {
                let _ = tx.send(());
            }
            emit_ws_state(app, server_id, "disconnected", None);
        }
    }

    pub fn disconnect_all(&self) {
        let mut map = self.conns.lock().expect("ws map poisoned");
        for (_, mut conn) in map.drain() {
            if let Some(tx) = conn.cancel_tx.take() {
                let _ = tx.send(());
            }
        }
    }

    fn register_connection(&self, server_id: &str) -> (u64, oneshot::Receiver<()>) {
        let generation = self.next_gen.fetch_add(1, Ordering::SeqCst);
        let (cancel_tx, cancel_rx) = oneshot::channel::<()>();

        // Cancel any previous connection for this server_id
        let mut map = self.conns.lock().expect("ws map poisoned");
        if let Some(mut old) = map.remove(server_id) {
            if let Some(tx) = old.cancel_tx.take() {
                let _ = tx.send(());
            }
        }
        map.insert(
            server_id.to_string(),
            ActiveWsConnection {
                generation,
                cancel_tx: Some(cancel_tx),
            },
        );
        (generation, cancel_rx)
    }

    fn run_if_current<F: FnOnce()>(&self, server_id: &str, generation: u64, f: F) -> bool {
        let map = self.conns.lock().expect("ws map poisoned");
        if map
            .get(server_id)
            .map(|c| c.generation == generation)
            .unwrap_or(false)
        {
            f();
            true
        } else {
            false
        }
    }

    fn emit_ws_event_if_current(
        &self,
        app: &AppHandle,
        server_id: &str,
        generation: u64,
        data: String,
    ) -> bool {
        self.run_if_current(server_id, generation, || {
            let _ = app.emit(
                "bridge-ws-event",
                BridgeWsEventPayload {
                    server_id: server_id.to_string(),
                    data,
                },
            );
        })
    }

    fn emit_ws_state_if_current(
        &self,
        app: &AppHandle,
        server_id: &str,
        generation: u64,
        state: &str,
        error: Option<String>,
    ) -> bool {
        self.run_if_current(server_id, generation, || {
            emit_ws_state(app, server_id, state, error);
        })
    }

    fn is_current(&self, server_id: &str, generation: u64) -> bool {
        let map = self.conns.lock().expect("ws map poisoned");
        map.get(server_id)
            .map(|c| c.generation == generation)
            .unwrap_or(false)
    }

    fn finish_and_run_if_current<F: FnOnce()>(
        &self,
        server_id: &str,
        generation: u64,
        f: F,
    ) -> bool {
        let mut map = self.conns.lock().expect("ws map poisoned");
        if map
            .get(server_id)
            .map(|c| c.generation == generation)
            .unwrap_or(false)
        {
            map.remove(server_id);
            f();
            true
        } else {
            false
        }
    }
}

fn extract_ws_close_info(msg: &Message) -> Option<(Option<u16>, Option<String>)> {
    match msg {
        Message::Close(frame) => {
            let code = frame.as_ref().map(|f| u16::from(f.code));
            let reason = frame.as_ref().map(|f| f.reason.to_string());
            Some((code, reason))
        }
        _ => None,
    }
}

fn emit_ws_state(app: &AppHandle, server_id: &str, state: &str, error: Option<String>) {
    emit_ws_state_with_close(app, server_id, state, error, None, None);
}

fn emit_ws_state_with_close(
    app: &AppHandle,
    server_id: &str,
    state: &str,
    error: Option<String>,
    code: Option<u16>,
    reason: Option<String>,
) {
    let _ = app.emit(
        "bridge-ws-state",
        BridgeWsStatePayload {
            server_id: server_id.to_string(),
            state: state.to_string(),
            error,
            code,
            reason,
        },
    );
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn strips_data_url_prefix_for_base64_uploads() {
        assert_eq!(
            strip_data_url_prefix("data:image/png;base64,iVBORw0KGgo="),
            "iVBORw0KGgo="
        );
        assert_eq!(strip_data_url_prefix("SGVsbG8="), "SGVsbG8=");
    }

    #[tokio::test]
    async fn upload_rejects_gemini_file_paths_and_invalid_schemes() {
        let clients = HttpClients::new();
        let res = execute_upload_file(
            &clients,
            BridgeUploadRequest {
                url: "http://127.0.0.1:8787/api/v1/sessions/s1/attachments".to_string(),
                token: "agyb_tok".to_string(),
                file_path: Some("~/.gemini/secret.json".to_string()),
                file_name: None,
                mime_type: None,
                base64_data: None,
                bypass_proxy: Some(true),
            },
        )
        .await;
        assert!(res.is_err());

        let bad_scheme = execute_http_request(
            &clients,
            BridgeHttpRequest {
                method: "GET".to_string(),
                url: "file:///etc/passwd".to_string(),
                token: String::new(),
                body: None,
                content_type: None,
                bypass_proxy: Some(true),
            },
        )
        .await;
        assert!(bad_scheme.is_err());
    }

    #[tokio::test]
    async fn bridge_http_always_connects_directly_ignoring_broken_proxy_env() {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        use tokio::net::TcpListener;

        let listener = TcpListener::bind("127.0.0.1:0").await.expect("bind local test server");
        let addr = listener.local_addr().expect("local addr");

        let server_task = tokio::spawn(async move {
            for _ in 0..2 {
                if let Ok((mut sock, _)) = listener.accept().await {
                    let mut buf = [0u8; 1024];
                    let _ = sock.read(&mut buf).await;
                    let resp = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: 15\r\nConnection: close\r\n\r\n{\"status\":\"ok\"}";
                    let _ = sock.write_all(resp.as_bytes()).await;
                }
            }
        });

        let prev_http = std::env::var("HTTP_PROXY").ok();
        let prev_https = std::env::var("HTTPS_PROXY").ok();
        std::env::set_var("HTTP_PROXY", "http://127.0.0.1:1");
        std::env::set_var("HTTPS_PROXY", "http://127.0.0.1:1");

        let clients = HttpClients::new();
        let url = format!("http://{addr}/api/v1/health");

        let r_default = execute_http_request(
            &clients,
            BridgeHttpRequest {
                method: "GET".to_string(),
                url: url.clone(),
                token: String::new(),
                body: None,
                content_type: None,
                bypass_proxy: None,
            },
        )
        .await;

        let r_false = execute_http_request(
            &clients,
            BridgeHttpRequest {
                method: "GET".to_string(),
                url,
                token: String::new(),
                body: None,
                content_type: None,
                bypass_proxy: Some(false),
            },
        )
        .await;

        match prev_http {
            Some(v) => std::env::set_var("HTTP_PROXY", v),
            None => std::env::remove_var("HTTP_PROXY"),
        }
        match prev_https {
            Some(v) => std::env::set_var("HTTPS_PROXY", v),
            None => std::env::remove_var("HTTPS_PROXY"),
        }
        let _ = server_task.await;

        let ok1 = r_default.expect("direct request with bypass_proxy=None should succeed");
        assert_eq!(ok1.status, 200);
        assert_eq!(ok1.body, r#"{"status":"ok"}"#);

        let ok2 = r_false.expect("direct request must stay direct even if bypass_proxy=Some(false)");
        assert_eq!(ok2.status, 200);
    }

    #[test]
    fn bounded_file_read_enforces_size_limit() {
        let dir = tempfile::tempdir().expect("tempdir");
        let file_path = dir.path().join("payload.bin");
        fs::write(&file_path, vec![b'x'; 16]).expect("write test payload");

        let ok = read_bounded_file(&file_path, 16).expect("file matching limit should succeed");
        assert_eq!(ok.len(), 16);

        let err = read_bounded_file(&file_path, 15).expect_err("file exceeding limit must fail");
        assert!(err.contains("exceeds maximum allowed upload size"));
    }

    #[tokio::test]
    async fn bounded_http_response_enforces_size_limit() {
        use tokio::io::{AsyncReadExt, AsyncWriteExt};
        use tokio::net::TcpListener;

        let listener = TcpListener::bind("127.0.0.1:0")
            .await
            .expect("bind local test server");
        let addr = listener.local_addr().expect("local addr");

        let server_task = tokio::spawn(async move {
            let responses = [
                format!(
                    "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nConnection: close\r\n\r\n{}",
                    "a".repeat(64)
                ),
                format!(
                    "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 64\r\nConnection: close\r\n\r\n{}",
                    "b".repeat(64)
                ),
                format!(
                    "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 16\r\nConnection: close\r\n\r\n{}",
                    "c".repeat(16)
                ),
            ];
            for resp_text in responses {
                if let Ok((mut sock, _)) = listener.accept().await {
                    let mut buf = [0u8; 1024];
                    let _ = sock.read(&mut buf).await;
                    let _ = sock.write_all(resp_text.as_bytes()).await;
                }
            }
        });

        let clients = HttpClients::new();
        let url = format!("http://{addr}/blob");

        let resp_stream = clients.client(true).get(&url).send().await.expect("send 1");
        assert!(read_bounded_response_bytes(resp_stream, 32).await.is_err());

        let resp_cl = clients.client(true).get(&url).send().await.expect("send 2");
        assert!(read_bounded_response_bytes(resp_cl, 32).await.is_err());

        let resp_ok = clients.client(true).get(&url).send().await.expect("send 3");
        let bytes = read_bounded_response_bytes(resp_ok, 32)
            .await
            .expect("body within cap should succeed");
        assert_eq!(bytes.len(), 16);

        let _ = server_task.await;
    }

    #[test]
    fn extracts_and_serializes_ws_close_frame_code_and_reason() {
        use tokio_tungstenite::tungstenite::protocol::frame::coding::CloseCode;
        use tokio_tungstenite::tungstenite::protocol::CloseFrame;

        let close_msg = Message::Close(Some(CloseFrame {
            code: CloseCode::from(4401u16),
            reason: "token rotated".into(),
        }));
        assert_eq!(
            extract_ws_close_info(&close_msg),
            Some((Some(4401), Some("token rotated".to_string())))
        );
        assert_eq!(
            extract_ws_close_info(&Message::Close(None)),
            Some((None, None))
        );
        assert_eq!(
            extract_ws_close_info(&Message::Ping(Vec::new().into())),
            None
        );

        let payload = BridgeWsStatePayload {
            server_id: "srv-1".to_string(),
            state: "disconnected".to_string(),
            error: None,
            code: Some(4401),
            reason: Some("token rotated".to_string()),
        };
        let json = serde_json::to_value(&payload).expect("serialize close payload");
        assert_eq!(json["code"], 4401);
        assert_eq!(json["reason"], "token rotated");

        let plain = BridgeWsStatePayload {
            server_id: "srv-1".to_string(),
            state: "connected".to_string(),
            error: None,
            code: None,
            reason: None,
        };
        let plain_json = serde_json::to_value(&plain).expect("serialize plain payload");
        assert!(plain_json.get("code").is_none());
        assert!(plain_json.get("reason").is_none());
    }

    #[test]
    fn ws_manager_generation_fence_suppresses_stale_emissions_and_disconnects() {
        let mgr = WsManager::new();
        let (gen1, mut cancel1) = mgr.register_connection("srv-1");
        assert!(mgr.is_current("srv-1", gen1));

        let mut emitted: Vec<&str> = Vec::new();
        assert!(mgr.run_if_current("srv-1", gen1, || emitted.push("gen1-frame")));

        // Replacing srv-1 cancels gen1 and advances active generation to gen2.
        let (gen2, _cancel2) = mgr.register_connection("srv-1");
        assert!(gen2 > gen1);
        assert!(cancel1.try_recv().is_ok());
        assert!(!mgr.is_current("srv-1", gen1));
        assert!(mgr.is_current("srv-1", gen2));

        // Stale gen1 frame and terminal disconnect MUST be suppressed without removing gen2.
        assert!(!mgr.run_if_current("srv-1", gen1, || emitted.push("stale-gen1-frame")));
        assert!(!mgr.finish_and_run_if_current("srv-1", gen1, || {
            emitted.push("stale-gen1-disconnect")
        }));
        assert!(mgr.is_current("srv-1", gen2));

        // Active gen2 emits and finishes cleanly once.
        assert!(mgr.run_if_current("srv-1", gen2, || emitted.push("gen2-frame")));
        assert!(mgr.finish_and_run_if_current("srv-1", gen2, || {
            emitted.push("gen2-disconnect")
        }));
        assert!(!mgr.is_current("srv-1", gen2));
        assert!(!mgr.finish_and_run_if_current("srv-1", gen2, || {
            emitted.push("gen2-dup-disconnect")
        }));

        assert_eq!(emitted, vec!["gen1-frame", "gen2-frame", "gen2-disconnect"]);
    }
}
