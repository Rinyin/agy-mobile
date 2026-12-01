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

    let raw_bytes = resp
        .bytes()
        .await
        .map_err(|e| format!("Failed reading bridge HTTP body: {e}"))?;

    // If binary (e.g. downloaded image attachment), return base64; otherwise UTF-8 text.
    let is_binary_ct = content_type.starts_with("image/")
        || content_type.starts_with("application/octet-stream")
        || content_type.starts_with("application/pdf");

    let body = if is_binary_ct {
        base64::engine::general_purpose::STANDARD.encode(&raw_bytes)
    } else {
        match String::from_utf8(raw_bytes.to_vec()) {
            Ok(s) => s,
            Err(_) => base64::engine::general_purpose::STANDARD.encode(&raw_bytes),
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
        let data = fs::read(&safe_path)
            .map_err(|e| format!("Failed to read file {}: {e}", safe_path.display()))?;
        let fname = safe_path
            .file_name()
            .and_then(|n| n.to_str())
            .unwrap_or("attachment.bin")
            .to_string();
        (data, fname)
    } else if let Some(ref b64) = req.base64_data {
        let cleaned = strip_data_url_prefix(b64);
        let data = base64::engine::general_purpose::STANDARD
            .decode(cleaned.trim())
            .map_err(|e| format!("Invalid base64 upload payload: {e}"))?;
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
    let body = resp
        .text()
        .await
        .map_err(|e| format!("Failed reading upload response body: {e}"))?;

    Ok(BridgeUploadResponse { status, body })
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

        let generation = self.next_gen.fetch_add(1, Ordering::SeqCst);
        let (cancel_tx, mut cancel_rx) = oneshot::channel::<()>();

        // Cancel any previous connection for this server_id
        {
            let mut map = self.conns.lock().expect("ws map poisoned");
            if let Some(mut old) = map.remove(&server_id) {
                if let Some(tx) = old.cancel_tx.take() {
                    let _ = tx.send(());
                }
            }
            map.insert(
                server_id.clone(),
                ActiveWsConnection {
                    generation,
                    cancel_tx: Some(cancel_tx),
                },
            );
        }

        let manager = std::sync::Arc::clone(self);
        let token = req.token.trim().to_string();

        tauri::async_runtime::spawn(async move {
            emit_ws_state(&app, &server_id, "connecting", None);

            let mut client_req = match ws_url.as_str().into_client_request() {
                Ok(r) => r,
                Err(err) => {
                    manager.finish_if_current(&server_id, generation);
                    emit_ws_state(
                        &app,
                        &server_id,
                        "error",
                        Some(format!("Invalid WS request: {err}")),
                    );
                    return;
                }
            };

            if !token.is_empty() {
                if let Ok(val) = HeaderValue::from_str(&format!("Bearer {token}")) {
                    client_req.headers_mut().insert("Authorization", val);
                }
            }

            // Direct TCP/TLS WebSocket connect with TCP_NODELAY enabled (disable_nagle=true) —
            // bypasses Windows HTTP system proxy for ultra-low-latency LAN & Tailscale streaming.
            let connect_fut = tokio_tungstenite::connect_async_with_config(client_req, None, true);
            let ws_stream = tokio::select! {
                _ = &mut cancel_rx => {
                    return;
                }
                res = tokio::time::timeout(Duration::from_secs(15), connect_fut) => {
                    match res {
                        Ok(Ok((stream, _resp))) => stream,
                        Ok(Err(err)) => {
                            if manager.finish_if_current(&server_id, generation) {
                                emit_ws_state(&app, &server_id, "error", Some(format!("WebSocket connect failed: {err}")));
                            }
                            return;
                        }
                        Err(_) => {
                            if manager.finish_if_current(&server_id, generation) {
                                emit_ws_state(&app, &server_id, "error", Some("WebSocket connect timed out.".to_string()));
                            }
                            return;
                        }
                    }
                }
            };

            if !manager.is_current(&server_id, generation) {
                return;
            }
            emit_ws_state(&app, &server_id, "connected", None);

            let (mut write, mut read) = ws_stream.split();
            let mut ping_interval = tokio::time::interval(Duration::from_secs(25));
            ping_interval.tick().await; // consume immediate first tick

            let mut close_error: Option<String> = None;

            loop {
                tokio::select! {
                    _ = &mut cancel_rx => {
                        let _ = write.send(Message::Close(None)).await;
                        break;
                    }
                    _ = ping_interval.tick() => {
                        if let Err(err) = write.send(Message::Ping(Vec::new().into())).await {
                            close_error = Some(format!("WebSocket ping failed: {err}"));
                            break;
                        }
                    }
                    maybe_msg = read.next() => {
                        match maybe_msg {
                            Some(Ok(Message::Text(text))) => {
                                let _ = app.emit(
                                    "bridge-ws-event",
                                    BridgeWsEventPayload {
                                        server_id: server_id.clone(),
                                        data: text.to_string(),
                                    },
                                );
                            }
                            Some(Ok(Message::Ping(payload))) => {
                                let _ = write.send(Message::Pong(payload)).await;
                            }
                            Some(Ok(Message::Pong(_))) => {}
                            Some(Ok(Message::Binary(bin))) => {
                                if let Ok(text) = String::from_utf8(bin.to_vec()) {
                                    let _ = app.emit(
                                        "bridge-ws-event",
                                        BridgeWsEventPayload {
                                            server_id: server_id.clone(),
                                            data: text,
                                        },
                                    );
                                }
                            }
                            Some(Ok(Message::Close(_))) => {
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

            if manager.finish_if_current(&server_id, generation) {
                if let Some(err) = close_error {
                    emit_ws_state(&app, &server_id, "error", Some(err));
                } else {
                    emit_ws_state(&app, &server_id, "disconnected", None);
                }
            }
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

    fn is_current(&self, server_id: &str, generation: u64) -> bool {
        let map = self.conns.lock().expect("ws map poisoned");
        map.get(server_id)
            .map(|c| c.generation == generation)
            .unwrap_or(false)
    }

    fn finish_if_current(&self, server_id: &str, generation: u64) -> bool {
        let mut map = self.conns.lock().expect("ws map poisoned");
        if map
            .get(server_id)
            .map(|c| c.generation == generation)
            .unwrap_or(false)
        {
            map.remove(server_id);
            true
        } else {
            false
        }
    }
}

fn emit_ws_state(app: &AppHandle, server_id: &str, state: &str, error: Option<String>) {
    let _ = app.emit(
        "bridge-ws-state",
        BridgeWsStatePayload {
            server_id: server_id.to_string(),
            state: state.to_string(),
            error,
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
}
