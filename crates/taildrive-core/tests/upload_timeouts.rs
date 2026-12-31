use std::time::{Duration, Instant};

use bytes::Bytes;
use taildrive_core::client::{ClientError, TailDriveClient, UploadBody};
use tokio::{
    io::{AsyncReadExt, AsyncWriteExt},
    net::{TcpListener, TcpSocket, TcpStream},
    time::timeout,
};

/// Accepted sockets hold little unread data, so the client notices how fast the server reads.
async fn client(io_timeout: Duration) -> (TailDriveClient, TcpListener) {
    let socket = TcpSocket::new_v4().unwrap();
    socket.set_recv_buffer_size(64 * 1024).unwrap();
    socket.bind("127.0.0.1:0".parse().unwrap()).unwrap();
    let listener = socket.listen(8).unwrap();
    let base = format!("http://{}", listener.local_addr().unwrap());
    let client = TailDriveClient::with_io_timeout(&base, None, io_timeout).unwrap();
    (client, listener)
}

fn body(length: usize) -> UploadBody {
    UploadBody::with_sha256(Bytes::from(vec![7; length]), "0".repeat(64))
}

/// Reads one request with a body of `length` bytes. For the first `slow` it takes 64 KiB at a time
/// with pauses, at most 3.2 MiB/s, so that even large socket buffers drain well within a second.
async fn read_request(socket: &mut TcpStream, length: usize, slow: Duration) {
    let started = Instant::now();
    let mut head = Vec::new();
    while !head.ends_with(b"\r\n\r\n") {
        head.push(socket.read_u8().await.unwrap());
    }
    let mut buffer = vec![0_u8; 256 * 1024];
    let mut received = 0;
    while received < length {
        let is_slow = started.elapsed() < slow;
        let limit = if is_slow { 64 * 1024 } else { buffer.len() };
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
    // More than the server reads slowly plus what the socket buffers can hide.
    const LENGTH: usize = 64 * 1024 * 1024;
    let io_timeout = Duration::from_secs(1);
    let (client, listener) = client(io_timeout).await;
    let server = tokio::spawn(async move {
        let (mut socket, _) = listener.accept().await.unwrap();
        read_request(&mut socket, LENGTH, 4 * io_timeout).await;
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
            read_request(&mut socket, length, Duration::ZERO).await;
            socket
        });
        assert_stalls(&client, length).await;
        drop(server.await.unwrap());
    }
}
