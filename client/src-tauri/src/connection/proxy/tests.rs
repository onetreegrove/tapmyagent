use super::*;
use russh::{keys::PrivateKey, server};
use tokio::io::duplex;

fn draft(address: &str, auth: &str) -> Draft {
    serde_json::from_value(
        json!({"name":"QA","address":address,"auth":auth,"username":"qa","secret":"pw"}),
    )
    .unwrap()
}
fn prepare(d: Draft, old: Option<&Proxy>) -> Result<Proxy> {
    Proxy::prepare(uuid::Uuid::new_v4().to_string(), d, old)
}
#[test]
fn reject_unsafe_headers_and_cross_target_secrets() {
    for bad in [
        "Host: h",
        "x: a\nX: b",
        "Proxy-Authorization: user",
        "Content-Length: 0",
        "Connection: close",
        "Bad name: x",
        "X: a\rb",
        "X: a\n\nY: b",
    ] {
        assert_eq!(headers(bad), Err(HEADERS));
    }
    for bad in [
        "ftp://host",
        "http://a:b@host",
        "https://server:0",
        "https://server/path",
        "ssh://user@ssh",
    ] {
        assert!(endpoint(bad).is_err());
    }
    let mut d = draft("https://proxy", "basic");
    d.headers = Some("X-Test: value".into());
    let first = prepare(d.clone(), None).unwrap();
    d.headers = None;
    d.secret = None;
    let updated = prepare(d.clone(), Some(&first)).unwrap();
    assert_eq!(updated.config.secret.as_deref(), Some("pw"));
    assert_eq!(updated.config.headers, first.config.headers);
    d.address = "http://proxy".into();
    assert!(prepare(d.clone(), Some(&first)).is_err());
    d.headers = Some(String::new());
    assert!(prepare(d.clone(), Some(&first)).is_err());
    d.address = "https://proxy".into();
    d.username = "another".into();
    assert!(prepare(d, Some(&first)).is_err());
}
#[tokio::test]
async fn connect_request_has_only_proxy_credentials() {
    let (mut client, mut server) = duplex(2048);
    let mut d = draft("http://proxy", "basic");
    d.headers = Some("X-Region: qa".into());
    server
        .write_all(b"HTTP/1.1 407 Proxy Authentication Required\r\n\r\n")
        .await
        .unwrap();
    assert_eq!(connect(&mut client, &d, "::1", 443).await, Err(REJECT));
    drop(client);
    let mut req = String::new();
    server.read_to_string(&mut req).await.unwrap();
    assert_eq!(req,"CONNECT [::1]:443 HTTP/1.1\r\nHost: [::1]:443\r\nProxy-Connection: Keep-Alive\r\nX-Region: qa\r\nProxy-Authorization: Basic cWE6cHc=\r\n\r\n");
    assert!(!transient(REJECT));
    assert_eq!(category(REJECT), Some("proxyAuth"));
}
#[tokio::test]
async fn socks_remote_dns_and_no_auth_downgrade() {
    let (mut client, mut server) = duplex(2048);
    let d = draft("socks5://proxy", "password");
    server
        .write_all(&[5, 2, 1, 0, 5, 0, 0, 1, 127, 0, 0, 1, 0, 0])
        .await
        .unwrap();
    socks(&mut client, &d, "qa.invalid", 443).await.unwrap();
    drop(client);
    let mut req = Vec::new();
    server.read_to_end(&mut req).await.unwrap();
    assert_eq!(
        req,
        b"\x05\x01\x02\x01\x02qa\x02pw\x05\x01\x00\x03\x0aqa.invalid\x01\xbb"
    );
    let (mut client, mut server) = duplex(64);
    server.write_all(&[5, 0]).await.unwrap();
    assert_eq!(socks(&mut client, &d, "::1", 443).await, Err(REJECT));
}

struct Jump;
impl server::Handler for Jump {
    type Error = russh::Error;
    async fn auth_password(
        &mut self,
        user: &str,
        password: &str,
    ) -> std::result::Result<server::Auth, Self::Error> {
        assert_eq!((user, password), ("qa", "pw"));
        Ok(server::Auth::Accept)
    }
    async fn auth_publickey(
        &mut self,
        user: &str,
        _key: server::VerifiedPublicKey<'_>,
    ) -> std::result::Result<server::Auth, Self::Error> {
        assert_eq!(user, "qa");
        Ok(server::Auth::Accept)
    }
    async fn channel_open_direct_tcpip(
        &mut self,
        channel: russh::Channel<server::Msg>,
        host: &str,
        port: u32,
        _origin: &str,
        _origin_port: u32,
        reply: server::ChannelOpenHandle,
        _session: &mut server::Session,
    ) -> std::result::Result<(), Self::Error> {
        assert_eq!((host, port), ("qa.invalid", 443));
        reply.accept().await;
        tokio::spawn(async move {
            let mut s = channel.into_stream();
            let b = s.read_u8().await.unwrap();
            s.write_u8(b).await.unwrap();
        });
        Ok(())
    }
}
fn test_key(seed: u8) -> PrivateKey {
    russh::keys::ssh_key::private::Ed25519Keypair::from_seed(&[seed; 32]).into()
}
#[tokio::test]
async fn ssh_checks_pin_and_forwards_with_password_or_key() {
    for mode in ["wrong_pin", "password", "key"] {
        let mut config = server::Config::default();
        config.keys.push(test_key(1));
        let (client, server) = duplex(65536);
        let handler = tokio::spawn(async move {
            if let Ok(h) = server::run_stream(Arc::new(config), server, Jump).await {
                let _ = h.await;
            }
        });
        let mut d = draft("ssh://jump", "password");
        d.fingerprint = test_key(if mode == "wrong_pin" { 2 } else { 1 })
            .public_key()
            .fingerprint(HashAlg::Sha256)
            .to_string();
        if mode == "key" {
            d.auth = Auth::Key;
            d.private_key = Some(
                test_key(3)
                    .to_openssh(Default::default())
                    .unwrap()
                    .to_string(),
            );
            d.secret = None;
        }
        timeout(Duration::from_secs(5), async {
            let stream = ssh_tunnel(client, &d, "qa.invalid", 443).await;
            if mode == "wrong_pin" {
                assert!(matches!(stream, Err(SSH_PIN)));
            } else {
                let mut s = stream.unwrap();
                s.write_u8(42).await.unwrap();
                assert_eq!(s.read_u8().await.unwrap(), 42);
            }
        })
        .await
        .unwrap();
        handler.abort();
    }
}

// Runs inside the isolated gateway smoke test with a read-only pairing.
pub(in crate::connection) async fn exercise(c: &Client, port: u16) {
    let listener = tokio::net::TcpListener::bind("127.0.0.1:0").await.unwrap();
    let mut routed = c.clone();
    let d = draft(
        &format!("http://{}", listener.local_addr().unwrap()),
        "bearer",
    );
    routed.set_proxy(Some(Arc::new(prepare(d, None).unwrap())));
    let relay = tokio::spawn(async move {
        for _ in 0..2 {
            let (mut incoming, _) = listener.accept().await.unwrap();
            let mut buf = Vec::new();
            while !buf.ends_with(b"\r\n\r\n") {
                assert!(buf.len() < 512);
                buf.push(incoming.read_u8().await.unwrap());
            }
            assert_eq!(String::from_utf8(buf).unwrap(),format!("CONNECT 127.0.0.1:{port} HTTP/1.1\r\nHost: 127.0.0.1:{port}\r\nProxy-Connection: Keep-Alive\r\nProxy-Authorization: Bearer pw\r\n\r\n"));
            let mut upstream = TcpStream::connect(("127.0.0.1", port)).await.unwrap();
            incoming
                .write_all(b"HTTP/1.1 200 OK\r\n\r\n")
                .await
                .unwrap();
            tokio::spawn(async move {
                let _ = tokio::io::copy_bidirectional(&mut incoming, &mut upstream).await;
            });
        }
    });
    let check = routed.diagnose(true).await.unwrap();
    assert!(check.get("engines").is_none());
    let report = routed.diagnose(false).await.unwrap();
    assert!(report["version"].is_string() && report["uptime"].is_u64());
    assert!(report["engines"].is_array());
    assert!(!report.to_string().contains(&c.token));
    relay.await.unwrap();
    // The real gateway still works, but losing the proxy must stop traffic.
    assert_eq!(routed.diagnose(false).await.unwrap_err(), UNAVAILABLE);
    let invalid_tls = draft(&format!("https://127.0.0.1:{port}"), "bearer");
    routed.set_proxy(Some(Arc::new(prepare(invalid_tls, None).unwrap())));
    assert_eq!(routed.diagnose(true).await.unwrap_err(), PROXY_CERT);
}
