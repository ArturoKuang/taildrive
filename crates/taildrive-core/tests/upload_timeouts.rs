use std::time::{Duration, Instant};

use bytes::Bytes;
use taildrive_core::client::{TailDriveClient, UploadBody};
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt},
    net::{TcpListener, TcpStream},
};

async fn client(io_timeout: Duration) -> (TailDriveClient, TcpListener) {
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let base = format!("http://{}", listener.local_addr().unwrap());
    let client = TailDriveClient::with_io_timeout(&base, None, io_timeout).unwrap();
    (client, listener)
}

/// Reads one request, pausing between reads like a slow link, and returns its body length.
async fn read_request(socket: &mut TcpStream, length: usize, pause: Duration) -> usize {
    let mut buffer = vec![0_u8; 64 * 1024];
    let mut request = Vec::new();
    loop {
        let read = socket.read(&mut buffer).await.unwrap();
        request.extend_from_slice(&buffer[..read]);
        let body = request
            .windows(4)
            .position(|window| window == b"\r\n\r\n")
            .map(|head| request.len() - head - 4);
        if read == 0 || body == Some(length) {
            return body.unwrap_or_default();
        }
        tokio::time::sleep(pause).await;
    }
}

#[tokio::test]
async fn slow_upload_outlives_the_io_timeout_while_it_keeps_moving() {
    const LENGTH: usize = 4 * 1024 * 1024;
    let io_timeout = Duration::from_secs(1);
    let (client, listener) = client(io_timeout).await;
    let server = tokio::spawn(async move {
        let (mut socket, _) = listener.accept().await.unwrap();
        let received = read_request(&mut socket, LENGTH, Duration::from_millis(40)).await;
        socket
            .write_all(b"HTTP/1.1 204 No Content\r\n\r\n")
            .await
            .unwrap();
        received
    });

    let started = Instant::now();
    let body = UploadBody::from_bytes(Bytes::from(vec![7; LENGTH]));
    client.put_part("u_slow", 1, body).await.unwrap();
    assert!(started.elapsed() > io_timeout, "the link was not slow");
    assert_eq!(server.await.unwrap(), LENGTH);
}

#[tokio::test]
async fn upload_stalls_are_still_detected() {
    let (client, listener) = client(Duration::from_millis(200)).await;
    let server = tokio::spawn(async move {
        // Takes the connection but never reads, so the body stops moving.
        let (unread, _) = listener.accept().await.unwrap();
        // Reads the whole request but never answers.
        let (mut silent, _) = listener.accept().await.unwrap();
        let received = read_request(&mut silent, 16, Duration::ZERO).await;
        (unread, silent, received)
    });

    let stuck = UploadBody::from_bytes(Bytes::from(vec![7; 16 * 1024 * 1024]));
    let error = client.put_part("u_stuck", 1, stuck).await.unwrap_err();
    assert!(error.is_retryable(), "{error}");

    let unanswered = UploadBody::from_bytes(Bytes::from(vec![7; 16]));
    let error = client
        .put_part("u_silent", 1, unanswered)
        .await
        .unwrap_err();
    assert!(error.is_retryable(), "{error}");
    assert_eq!(server.await.unwrap().2, 16);
}
