use std::time::{Duration, Instant};

use bytes::Bytes;
use taildrive_core::client::{ClientError, TailDriveClient, UploadBody};
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt},
    net::{TcpListener, TcpSocket, TcpStream},
    time::timeout,
};

/// Accepted sockets hold little unread data, so the client notices how fast the server reads.
async fn client(upload_stall: Duration) -> (TailDriveClient, TcpListener) {
    let socket = TcpSocket::new_v4().unwrap();
    socket.set_recv_buffer_size(64 * 1024).unwrap();
    socket.bind("127.0.0.1:0".parse().unwrap()).unwrap();
    let listener = socket.listen(8).unwrap();
    let base = format!("http://{}", listener.local_addr().unwrap());
    let long = Duration::from_secs(30);
    let client = TailDriveClient::with_io_timeouts(&base, None, long, upload_stall, long).unwrap();
    (client, listener)
}

fn body(length: usize) -> UploadBody {
    UploadBody::with_sha256(Bytes::from(vec![7; length]), "0".repeat(64))
}

/// Reads one request with a body of `length` bytes. For the first `slow` it takes at most `step`
/// bytes at a time with pauses of 20 ms.
async fn read_request(socket: &mut TcpStream, length: usize, step: usize, slow: Duration) {
    let started = Instant::now();
    let mut head = Vec::new();
    while !head.ends_with(b"\r\n\r\n") {
        head.push(socket.read_u8().await.unwrap());
    }
    let mut buffer = vec![0_u8; 256 * 1024];
    let mut received = 0;
    while received < length {
        let is_slow = started.elapsed() < slow;
        let limit = if is_slow { step } else { buffer.len() };
        let read = socket.read(&mut buffer[..limit]).await.unwrap();
        assert_ne!(read, 0, "the client gave up after {received} bytes");
        received += read;
        if is_slow {
            tokio::time::sleep(Duration::from_millis(20)).await;
        }
    }
}

#[tokio::test]
async fn a_slow_upload_goes_on_while_it_keeps_moving() {
    // More than the server reads slowly plus what the socket buffers can hide. Those hold a few
    // MiB at most, and empty well within the timeout.
    const LENGTH: usize = 64 * 1024 * 1024;
    const STEP: usize = 128 * 1024;
    let stall = Duration::from_secs(2);
    let (client, listener) = client(stall).await;
    let server = tokio::spawn(async move {
        let (mut socket, _) = listener.accept().await.unwrap();
        read_request(&mut socket, LENGTH, STEP, 5 * stall / 2).await;
        let reply = b"HTTP/1.1 204 No Content\r\n\r\n";
        socket.write_all(reply).await.unwrap();
    });

    client.put_part("u_slow", 1, body(LENGTH)).await.unwrap();
    server.await.unwrap();
}

/// The sockets take this whole body at once, long before the server has read it.
#[tokio::test]
async fn an_upload_may_wait_for_what_the_system_has_buffered() {
    const LENGTH: usize = 1536 * 1024;
    let listener = TcpListener::bind("127.0.0.1:0").await.unwrap();
    let base = format!("http://{}", listener.local_addr().unwrap());
    let io_timeout = Duration::from_millis(500);
    let client = TailDriveClient::with_io_timeout(&base, None, io_timeout).unwrap();
    let server = tokio::spawn(async move {
        let (mut socket, _) = listener.accept().await.unwrap();
        read_request(&mut socket, LENGTH, 8 * 1024, Duration::MAX).await;
        let reply = b"HTTP/1.1 204 No Content\r\n\r\n";
        socket.write_all(reply).await.unwrap();
    });

    client.put_part("u_slow", 1, body(LENGTH)).await.unwrap();
    server.await.unwrap();
}

async fn assert_stalls(client: &TailDriveClient, length: usize) {
    let upload = client.put_part("u_stalled", 1, body(length));
    let result = timeout(Duration::from_secs(10), upload).await;
    let error = result.expect("no timeout after 10 s").unwrap_err();
    assert!(matches!(error, ClientError::UploadStalled(_)), "{error}");
    assert!(error.is_retryable());
}

#[tokio::test]
async fn an_upload_that_the_server_stops_reading_times_out() {
    let (client, listener) = client(Duration::from_millis(200)).await;
    let server = tokio::spawn(async move { listener.accept().await.unwrap() });
    assert_stalls(&client, 16 * 1024 * 1024).await;
    drop(server.await.unwrap());
}

#[tokio::test]
async fn an_upload_that_the_server_never_answers_times_out() {
    for length in [16, 2 * 1024 * 1024] {
        let (client, listener) = client(Duration::from_millis(500)).await;
        let server = tokio::spawn(async move {
            let (mut socket, _) = listener.accept().await.unwrap();
            read_request(&mut socket, length, 0, Duration::ZERO).await;
            socket
        });
        assert_stalls(&client, length).await;
        drop(server.await.unwrap());
    }
}
