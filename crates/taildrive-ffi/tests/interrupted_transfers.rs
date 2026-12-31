//! Transfers that are cancelled or disturbed while they run, against a scripted server.

use std::{
    io::{Read, Write},
    net::{TcpListener, TcpStream},
    path::Path,
    sync::{
        Arc, Once,
        atomic::{AtomicBool, Ordering},
    },
    thread,
    time::{Duration, Instant},
};

use taildrive_ffi::{FfiError, TailDriveFfiClient, TransferObserver};

const STRIPE: usize = 2 * 1024 * 1024;

/// What the server does with a request after reading all of it.
enum Reply {
    Send(Vec<u8>),
    /// Sends this much and then leaves the connection open without another byte.
    Stall(Vec<u8>),
}

fn response(status: &str, headers: &str, body: &[u8]) -> Vec<u8> {
    let mut bytes = format!(
        "HTTP/1.1 {status}\r\nContent-Length: {}\r\n{headers}\r\n",
        body.len()
    )
    .into_bytes();
    bytes.extend_from_slice(body);
    bytes
}

fn header<'a>(head: &'a str, name: &str) -> Option<&'a str> {
    head.lines()
        .filter_map(|line| line.split_once(':'))
        .find(|(key, _)| key.eq_ignore_ascii_case(name))
        .map(|(_, value)| value.trim())
}

/// Reads one request and returns its head, or `None` once the client has closed the connection.
fn read_request(socket: &mut TcpStream) -> Option<String> {
    let mut head = Vec::new();
    let mut byte = [0_u8];
    while !head.ends_with(b"\r\n\r\n") {
        socket.read_exact(&mut byte).ok()?;
        head.push(byte[0]);
    }
    let head = String::from_utf8(head).expect("request head");
    let length = header(&head, "content-length").map_or(0, |value| value.parse().expect("length"));
    let read = std::io::copy(&mut socket.take(length), &mut std::io::sink()).ok()?;
    (read == length).then_some(head)
}

fn serve(handler: impl Fn(&str) -> Reply + Send + Sync + 'static) -> Arc<TailDriveFfiClient> {
    let listener = TcpListener::bind("127.0.0.1:0").expect("bind");
    let address = listener.local_addr().expect("address");
    let handler = Arc::new(handler);
    thread::spawn(move || {
        for socket in listener.incoming() {
            let mut socket = socket.expect("connection");
            let handler = handler.clone();
            thread::spawn(move || {
                while let Some(head) = read_request(&mut socket) {
                    let (Reply::Send(bytes) | Reply::Stall(bytes)) = &handler(&head);
                    if socket.write_all(bytes).is_err() {
                        return;
                    }
                }
            });
        }
    });
    TailDriveFfiClient::new(format!("http://{address}"), None).expect("client")
}

/// Allows the transfer to go on until the deadline.
struct StopAt(Instant);

impl TransferObserver for StopAt {
    fn progress(&self, _bytes: u64, _total: u64) -> bool {
        Instant::now() < self.0
    }
}

fn text(path: &Path) -> String {
    path.to_str().expect("UTF-8 path").to_owned()
}

/// Cancels `transfer` after half a second and checks that it returns soon after.
fn assert_cancels_promptly<T>(
    transfer: impl FnOnce(Option<Box<dyn TransferObserver>>) -> Result<T, FfiError>,
) {
    let stop_at = Instant::now() + Duration::from_millis(500);
    let error = transfer(Some(Box::new(StopAt(stop_at)))).err();
    let late = stop_at.elapsed();
    assert!(matches!(error, Some(FfiError::Cancelled)), "{error:?}");
    assert!(
        late < Duration::from_secs(5),
        "returned {late:?} after being cancelled"
    );
}

fn stalling_download(stalls: impl Fn(usize) -> bool + Send + Sync + 'static) {
    const TOTAL: usize = 5 * STRIPE;
    let client = serve(move |head| {
        let range = header(head, "range").and_then(|value| value.strip_prefix("bytes="));
        let (start, end) = range
            .and_then(|range| range.split_once('-'))
            .expect("range");
        let (start, end): (usize, usize) =
            (start.parse().expect("start"), end.parse().expect("end"));
        let end = end.min(TOTAL - 1);
        let headers = format!(
            "Content-Range: bytes {start}-{end}/{TOTAL}\r\nETag: \"v1\"\r\nX-Content-SHA256: {}\r\n",
            "0".repeat(64)
        );
        let mut bytes = response("206 Partial Content", &headers, &vec![7; end - start + 1]);
        if stalls(start) {
            bytes.truncate(64 * 1024);
            return Reply::Stall(bytes);
        }
        Reply::Send(bytes)
    });
    let dir = tempfile::tempdir().expect("directory");
    let destination = dir.path().join("file");
    assert_cancels_promptly(|observer| {
        client.download_with_progress("file.bin".into(), text(&destination), observer)
    });
    let left = std::fs::read_dir(dir.path()).expect("listing").count();
    assert_eq!(left, 0, "a cancelled download must not leave files behind");
}

#[test]
fn cancelling_a_download_does_not_wait_for_a_stalled_stripe() {
    stalling_download(|start| start == STRIPE);
}

#[test]
fn cancelling_a_download_works_while_every_connection_is_stalled() {
    stalling_download(|_| true);
}

#[test]
fn cancelling_an_upload_does_not_wait_for_stalled_replies() {
    const PART: usize = 1024 * 1024;
    let aborted = Arc::new(AtomicBool::new(false));
    let saw_abort = aborted.clone();
    let client = serve(move |head| {
        if head.starts_with("POST /v1/uploads ") {
            let session = format!(r#"{{"upload_id":"u1","part_size":{PART}}}"#);
            let json = "Content-Type: application/json\r\n";
            Reply::Send(response("201 Created", json, session.as_bytes()))
        } else if head.starts_with("DELETE /v1/uploads/u1 ") {
            saw_abort.store(true, Ordering::SeqCst);
            Reply::Send(response("204 No Content", "", b""))
        } else {
            Reply::Stall(Vec::new())
        }
    });
    let dir = tempfile::tempdir().expect("directory");
    let source = dir.path().join("file");
    std::fs::write(&source, vec![7; 6 * PART]).expect("source");
    assert_cancels_promptly(|observer| {
        client.upload_with_progress("file.bin".into(), text(&source), None, observer)
    });
    assert!(
        aborted.load(Ordering::SeqCst),
        "the server must be told to drop the parts"
    );
}

/// Applies `change` to the source when the first part arrives. Every reply waits for it, so the
/// rest of the file is read afterwards.
fn upload_while_changing(change: impl Fn(&Path) + Send + Sync + 'static) {
    const PART: usize = 64 * 1024;
    let dir = tempfile::tempdir().expect("directory");
    let source = dir.path().join("file");
    std::fs::write(&source, vec![b'A'; 100 * PART]).expect("source");

    let (completed, aborted) = (
        Arc::new(AtomicBool::new(false)),
        Arc::new(AtomicBool::new(false)),
    );
    let (saw_complete, saw_abort) = (completed.clone(), aborted.clone());
    let changed = Once::new();
    let changing = source.clone();
    let client = serve(move |head| {
        if head.starts_with("POST /v1/uploads ") {
            let session = format!(r#"{{"upload_id":"u1","part_size":{PART}}}"#);
            let json = "Content-Type: application/json\r\n";
            return Reply::Send(response("201 Created", json, session.as_bytes()));
        }
        if head.starts_with("PUT /v1/uploads/u1/parts/") {
            changed.call_once(|| change(&changing));
        } else if head.starts_with("POST /v1/uploads/u1/complete ") {
            saw_complete.store(true, Ordering::SeqCst);
        } else if head.starts_with("DELETE /v1/uploads/u1 ") {
            saw_abort.store(true, Ordering::SeqCst);
        }
        Reply::Send(response("204 No Content", "", b""))
    });

    let error = client
        .upload_file("file.bin".into(), text(&source), None)
        .err();
    assert!(
        matches!(&error, Some(FfiError::Http { code, retryable: true, .. }) if code == "ERR_SOURCE_CHANGED"),
        "{error:?}"
    );
    assert!(
        !completed.load(Ordering::SeqCst),
        "nothing may be committed"
    );
    assert!(aborted.load(Ordering::SeqCst), "the parts must be dropped");
}

fn open_for_writing(path: &Path) -> std::fs::File {
    let mut options = std::fs::OpenOptions::new();
    options.write(true).open(path).expect("open source")
}

#[test]
fn a_file_overwritten_during_its_upload_is_not_committed() {
    upload_while_changing(|path| {
        let mut file = open_for_writing(path);
        file.write_all(&vec![b'B'; 100 * 64 * 1024]).expect("write");
    });
}

#[test]
fn a_file_that_grows_during_its_upload_is_not_committed() {
    upload_while_changing(|path| {
        let mut options = std::fs::OpenOptions::new();
        let mut file = options.append(true).open(path).expect("open source");
        file.write_all(b"more").expect("append");
    });
}

#[test]
fn a_file_that_shrinks_during_its_upload_is_retried() {
    upload_while_changing(|path| open_for_writing(path).set_len(1).expect("truncate"));
}
