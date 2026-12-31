//! Transfers that are cancelled or disturbed while they run, against a scripted server.

use std::{
    io::{Read, Write},
    net::{Shutdown, TcpListener, TcpStream},
    path::Path,
    sync::{Arc, Mutex, Once},
    thread,
    time::{Duration, Instant, SystemTime},
};

use taildrive_ffi::{
    FfiError, TailDriveFfiClient, TransferObserver, UploadResult, hash_file_sha256,
};

const STRIPE: usize = 2 * 1024 * 1024;
const PART: usize = 64 * 1024;
/// Uploads up to 4 MiB take a single request.
const SMALL: usize = 512 * 1024;
const LARGE: usize = 100 * PART;
const JSON: &str = "Content-Type: application/json\r\n";

enum Reply {
    Send(Vec<u8>),
    /// Sends this much and then leaves the connection open without another byte.
    Stall(Vec<u8>),
}

struct Request<'a> {
    head: String,
    body_left: u64,
    socket: &'a mut TcpStream,
}

impl<'a> Request<'a> {
    /// `None` once the client has closed the connection.
    fn read(socket: &'a mut TcpStream) -> Option<Self> {
        let mut head = Vec::new();
        let mut byte = [0_u8];
        while !head.ends_with(b"\r\n\r\n") {
            socket.read_exact(&mut byte).ok()?;
            head.push(byte[0]);
        }
        let mut request = Self {
            head: String::from_utf8(head).expect("request head"),
            body_left: 0,
            socket,
        };
        let length = request.header("content-length");
        request.body_left = length.map_or(0, |value| value.parse().expect("length"));
        Some(request)
    }

    fn is(&self, start: &str) -> bool {
        self.head.starts_with(start)
    }

    fn header(&self, name: &str) -> Option<&str> {
        self.head
            .lines()
            .filter_map(|line| line.split_once(':'))
            .find(|(key, _)| key.eq_ignore_ascii_case(name))
            .map(|(_, value)| value.trim())
    }

    /// False if the client closed the connection first.
    fn read_body(&mut self) -> bool {
        let mut body = (&mut *self.socket).take(self.body_left);
        let read = std::io::copy(&mut body, &mut std::io::sink());
        read.is_ok_and(|read| read == std::mem::take(&mut self.body_left))
    }

    fn client_is_waiting(&self) -> bool {
        self.socket.set_nonblocking(true).expect("non-blocking");
        let closed = matches!(self.socket.peek(&mut [0]), Ok(0));
        self.socket.set_nonblocking(false).expect("blocking");
        !closed
    }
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

fn refusal(status: &str, code: &str) -> Vec<u8> {
    let error = format!(
        r#"{{"error":{{"code":"{code}","message":"no","retryable":false,"details":null}}}}"#
    );
    response(status, JSON, error.as_bytes())
}

fn serve(
    handler: impl Fn(&mut Request<'_>) -> Reply + Send + Sync + 'static,
) -> Arc<TailDriveFfiClient> {
    let listener = TcpListener::bind("127.0.0.1:0").expect("bind");
    let address = listener.local_addr().expect("address");
    let handler = Arc::new(handler);
    thread::spawn(move || {
        for socket in listener.incoming() {
            let mut socket = socket.expect("connection");
            let handler = handler.clone();
            thread::spawn(move || {
                while let Some(mut request) = Request::read(&mut socket) {
                    let reply = handler(&mut request);
                    let (Reply::Send(bytes) | Reply::Stall(bytes)) = &reply;
                    if socket.write_all(bytes).is_err() {
                        return;
                    }
                    if matches!(reply, Reply::Stall(_)) {
                        loop {
                            thread::park();
                        }
                    }
                }
            });
        }
    });
    TailDriveFfiClient::new(format!("http://{address}"), None).expect("client")
}

/// What a server remembers of one file. Its methods answer like the real server.
#[derive(Default)]
struct Store {
    session: Mutex<bool>,
    /// Held while the server uses the session. Dropping the session waits for it.
    busy: Mutex<()>,
    saved: Mutex<Option<String>>,
}

impl Store {
    /// Has the content of `source` already.
    fn with(source: &Source) -> Self {
        let sha256 = hash_file_sha256(source.path.clone()).expect("digest");
        Self {
            saved: Mutex::new(Some(sha256)),
            ..Self::default()
        }
    }

    fn save(&self, request: &Request<'_>) -> Vec<u8> {
        let sha256 = request.header("x-content-sha256").expect("digest");
        *self.saved.lock().expect("saved") = Some(sha256.to_owned());
        *self.session.lock().expect("session") = false;
        let reply = format!(r#"{{"item":{},"quota":{QUOTA}}}"#, item(sha256));
        response("201 Created", JSON, reply.as_bytes())
    }

    fn open_session(&self) -> Vec<u8> {
        if std::mem::replace(&mut *self.session.lock().expect("session"), true) {
            return refusal("409 Conflict", "ERR_CONFLICT");
        }
        let session = format!(r#"{{"upload_id":"u1","part_size":{PART}}}"#);
        response("201 Created", JSON, session.as_bytes())
    }

    fn drop_session(&self) -> Vec<u8> {
        let _idle = self.busy.lock().expect("busy");
        if std::mem::take(&mut *self.session.lock().expect("session")) {
            return response("204 No Content", "", b"");
        }
        refusal("404 Not Found", "ERR_NOT_FOUND")
    }

    /// Everything that needs no special behavior in a test.
    fn answer(&self, request: &mut Request<'_>) -> Vec<u8> {
        request.read_body();
        if request.is("POST /v1/uploads ") {
            return self.open_session();
        } else if request.is("PUT /v1/uploads/u1/parts/") {
            return response("204 No Content", "", b"");
        } else if request.is("DELETE /v1/uploads/u1 ") {
            return self.drop_session();
        } else if request.is("POST /v1/uploads/u1/complete ") || request.is("PUT /v1/files?") {
            return self.save(request);
        }
        let saved = self.saved.lock().expect("saved").clone();
        if request.is("HEAD /v1/files/content?") {
            return match saved {
                Some(sha256) => response("200 OK", &format!("X-Content-SHA256: {sha256}\r\n"), b""),
                None => response("404 Not Found", "", b""),
            };
        } else if request.is("GET /v1/files?") {
            let items = saved.map_or(String::new(), |sha256| item(&sha256));
            let list = format!(r#"{{"path":"","items":[{items}],"next_cursor":null}}"#);
            return response("200 OK", JSON, list.as_bytes());
        }
        assert!(request.is("GET /v1/health "), "{}", request.head);
        let health = format!(
            r#"{{"status":"ok","node":"n","tailnet_user":null,"storage_driver":"d","quota":{QUOTA}}}"#
        );
        response("200 OK", JSON, health.as_bytes())
    }

    fn saved(&self) -> Option<String> {
        self.saved.lock().expect("saved").clone()
    }
}

const QUOTA: &str = r#"{"used_bytes":1,"limit_bytes":9,"remaining_bytes":8,"disk_free_bytes":null,"disk_floor_bytes":0,"status":"ok"}"#;

fn item(sha256: &str) -> String {
    format!(
        r#"{{"id":"f1","name":"file.bin","path":"file.bin","type":"file","size_bytes":1,"mime":null,"sha256":"{sha256}","version":1,"etag":"\"{sha256}\"","updated_at":"2026-01-01T00:00:00Z"}}"#
    )
}

/// Asks to stop once `after` has passed since the start of the transfer, or since a moment that
/// the test marks later. Remembers when it asked.
#[derive(Clone)]
struct Stop(Arc<Mutex<Option<Instant>>>);

impl Stop {
    fn after(delay: Duration) -> Self {
        Self(Arc::new(Mutex::new(Some(Instant::now() + delay))))
    }

    fn when_told() -> Self {
        Self(Arc::new(Mutex::new(None)))
    }

    fn now(&self) {
        let mut at = self.0.lock().expect("stop time");
        at.get_or_insert_with(Instant::now);
    }

    fn observer(&self) -> Option<Box<dyn TransferObserver>> {
        Some(Box::new(self.clone()))
    }

    /// It may take five seconds to learn from the server what became of an upload.
    fn assert_prompt(&self) {
        let late = self.0.lock().expect("stop time").expect("told to stop");
        let late = late.elapsed();
        assert!(
            late < Duration::from_secs(10),
            "returned {late:?} after being cancelled"
        );
    }
}

impl TransferObserver for Stop {
    fn progress(&self, _bytes: u64, _total: u64) -> bool {
        let at = *self.0.lock().expect("stop time");
        at.is_none_or(|at| Instant::now() < at)
    }
}

struct Source {
    _dir: tempfile::TempDir,
    path: String,
}

/// A file last modified long ago, so that any later edit gets another time.
fn source(size: usize) -> Source {
    let dir = tempfile::tempdir().expect("directory");
    let path = dir.path().join("file");
    std::fs::write(&path, vec![b'A'; size]).expect("source");
    set_modified(&path, SystemTime::UNIX_EPOCH + Duration::from_secs(1 << 30));
    let path = text(&path);
    Source { _dir: dir, path }
}

fn text(path: &Path) -> String {
    path.to_str().expect("UTF-8 path").to_owned()
}

fn open_for_writing(path: &Path) -> std::fs::File {
    let mut options = std::fs::OpenOptions::new();
    options.write(true).open(path).expect("open source")
}

fn set_modified(path: &Path, time: SystemTime) {
    let file = open_for_writing(path);
    file.set_modified(time).expect("modification time");
}

fn assert_cancelled<T>(result: Result<T, FfiError>, stop: &Stop) {
    let error = result.err();
    assert!(matches!(error, Some(FfiError::Cancelled)), "{error:?}");
    stop.assert_prompt();
}

fn stalling_download(stalls: impl Fn(usize) -> bool + Send + Sync + 'static, sent: usize) {
    const TOTAL: usize = 5 * STRIPE;
    let client = serve(move |request| {
        let range = request.header("range").expect("range");
        let range = range.strip_prefix("bytes=").and_then(|r| r.split_once('-'));
        let (start, end) = range.expect("bounds");
        let (start, end): (usize, usize) =
            (start.parse().expect("start"), end.parse().expect("end"));
        let end = end.min(TOTAL - 1);
        let headers = format!(
            "Content-Range: bytes {start}-{end}/{TOTAL}\r\nETag: \"v1\"\r\nX-Content-SHA256: {}\r\n",
            "0".repeat(64)
        );
        let mut bytes = response("206 Partial Content", &headers, &vec![7; end - start + 1]);
        if stalls(start) {
            bytes.truncate(sent);
            return Reply::Stall(bytes);
        }
        Reply::Send(bytes)
    });
    let dir = tempfile::tempdir().expect("directory");
    let destination = text(&dir.path().join("file"));
    let stop = Stop::after(Duration::from_millis(500));
    let result = client.download_with_progress("file.bin".into(), destination, stop.observer());
    assert_cancelled(result, &stop);
    let left = std::fs::read_dir(dir.path()).expect("listing").count();
    assert_eq!(left, 0, "a cancelled download must not leave files behind");
}

#[test]
fn cancelling_a_download_does_not_wait_for_a_stalled_stripe() {
    stalling_download(|start| start == STRIPE, PART);
}

#[test]
fn cancelling_a_download_works_while_every_connection_is_stalled() {
    stalling_download(|_| true, PART);
}

#[test]
fn cancelling_a_download_does_not_wait_for_its_headers() {
    stalling_download(|_| true, 0);
}

#[test]
fn cancelling_an_upload_does_not_wait_for_stalled_replies() {
    let store = Arc::new(Store::default());
    let server = store.clone();
    let client = serve(move |request| {
        if request.is("PUT /v1/uploads/u1/parts/") {
            return Reply::Stall(Vec::new());
        }
        Reply::Send(server.answer(request))
    });
    let source = source(LARGE);
    let stop = Stop::after(Duration::from_millis(500));
    let upload = client.upload_with_progress(
        "file.bin".into(),
        source.path.clone(),
        None,
        stop.observer(),
    );
    assert_cancelled(upload, &stop);
    let left = *store.session.lock().expect("session");
    assert!(!left, "the server must be told to drop the parts");
}

#[test]
fn cancelling_a_small_upload_does_not_wait_for_a_stalled_body() {
    // The server takes the connection but never reads the body, so it cannot save the file.
    let client = serve(|_| Reply::Stall(Vec::new()));
    let source = source(4 * 1024 * 1024);
    let stop = Stop::after(Duration::from_millis(500));
    let upload = client.upload_with_progress(
        "file.bin".into(),
        source.path.clone(),
        None,
        stop.observer(),
    );
    assert_cancelled(upload, &stop);
    let late = stop.0.lock().expect("stop time").expect("time").elapsed();
    assert!(
        late < Duration::from_secs(2),
        "nothing to wait for: {late:?}"
    );
}

/// What the server does once it has the whole file, which is also when the upload is cancelled.
#[derive(Clone, Copy)]
enum Saving {
    /// Starts to read the file only a second after the upload is cancelled, and then saves it.
    Late,
    /// Saves the file and replies a second later.
    Slowly,
    /// Saves the file, but the reply is lost.
    Unheard,
    /// Never gets to it.
    Never,
}

fn cancel_while_saving(
    size: usize,
    saving: Saving,
) -> (Result<UploadResult, FfiError>, Arc<Store>) {
    cancel_while_saving_to(Arc::new(Store::default()), size, saving)
}

fn cancel_while_saving_to(
    store: Arc<Store>,
    size: usize,
    saving: Saving,
) -> (Result<UploadResult, FfiError>, Arc<Store>) {
    let server = store.clone();
    let stop = Stop::when_told();
    let cancel = stop.clone();
    let client = serve(move |request| {
        if !request.is("PUT /v1/files?") && !request.is("POST /v1/uploads/u1/complete ") {
            return Reply::Send(server.answer(request));
        }
        if matches!(saving, Saving::Late) {
            cancel.now();
            thread::sleep(Duration::from_secs(1));
        }
        request.read_body();
        cancel.now();
        match saving {
            Saving::Late => Reply::Send(server.save(request)),
            Saving::Slowly => {
                let _busy = server.busy.lock().expect("busy");
                thread::sleep(Duration::from_secs(1));
                Reply::Send(server.save(request))
            }
            Saving::Unheard => {
                server.save(request);
                Reply::Stall(Vec::new())
            }
            Saving::Never => Reply::Stall(Vec::new()),
        }
    });
    let source = source(size);
    let result = client.upload_with_progress(
        "file.bin".into(),
        source.path.clone(),
        None,
        stop.observer(),
    );
    stop.assert_prompt();
    (result, store)
}

#[test]
fn an_upload_that_the_server_saved_is_not_reported_as_cancelled() {
    for size in [SMALL, LARGE] {
        for saving in [Saving::Slowly, Saving::Unheard] {
            let (result, store) = cancel_while_saving(size, saving);
            let item = result.expect("the server has the file").item;
            assert_eq!(item.path, "file.bin");
            assert!(item.sha256.is_some() && item.sha256 == store.saved());
        }
    }
}

/// By then the system has taken the whole body, and nothing can call it back.
#[test]
fn a_small_upload_may_be_saved_by_a_server_that_had_read_nothing_when_it_was_cancelled() {
    for size in [0, 100 * 1024] {
        let (result, store) = cancel_while_saving(size, Saving::Late);
        let item = result.expect("the server has the file").item;
        assert!(item.sha256.is_some() && item.sha256 == store.saved());
    }
}

#[test]
fn an_upload_whose_reply_is_lost_succeeds_if_the_server_saved_it() {
    for size in [SMALL, LARGE] {
        let store = Arc::new(Store::default());
        let server = store.clone();
        let client = serve(move |request| {
            let reply = server.answer(request);
            if request.is("PUT /v1/files?") || request.is("POST /v1/uploads/u1/complete ") {
                request.socket.shutdown(Shutdown::Both).expect("hang up");
            }
            Reply::Send(reply)
        });
        let source = source(size);
        let result = client.upload_file("file.bin".into(), source.path.clone(), None);
        let item = result.expect("the server has the file").item;
        assert!(item.sha256.is_some() && item.sha256 == store.saved());
    }
}

#[test]
fn cancelling_while_the_server_does_not_get_to_saving_the_file_is_bounded() {
    for size in [SMALL, LARGE] {
        let (result, store) = cancel_while_saving(size, Saving::Never);
        assert!(matches!(result, Err(FfiError::Cancelled)));
        let left = *store.session.lock().expect("session");
        assert!(!left, "the server must be told to drop the parts");
    }
}

/// The remote file has this content from an earlier attempt, so this one can only be refused.
#[test]
fn cancelling_an_upload_of_saved_content_succeeds() {
    for size in [SMALL, LARGE] {
        let store = Arc::new(Store::with(&source(size)));
        let (result, store) = cancel_while_saving_to(store, size, Saving::Never);
        let item = result.expect("the server has the file").item;
        assert_eq!(item.sha256, store.saved());
        let left = *store.session.lock().expect("session");
        assert!(!left, "the server must be told to drop the parts");
    }
}

/// Uploads to a server that has `stored` and refuses to save anything with this answer.
fn refused_upload(
    size: usize,
    stored: &Source,
    status: &'static str,
    code: &'static str,
) -> Result<UploadResult, FfiError> {
    let store = Store::with(stored);
    let client = serve(move |request| {
        if !request.is("PUT /v1/files?") && !request.is("POST /v1/uploads/u1/complete ") {
            return Reply::Send(store.answer(request));
        }
        request.read_body();
        Reply::Send(refusal(status, code))
    });
    client.upload_file("file.bin".into(), source(size).path.clone(), None)
}

#[test]
fn only_an_upload_that_came_second_may_be_refused_and_succeed() {
    for size in [SMALL, LARGE] {
        let (same, other) = (source(size), source(size + 1));
        for (status, code) in [
            ("409 Conflict", "ERR_CONFLICT"),
            ("404 Not Found", "ERR_NOT_FOUND"),
        ] {
            let result = refused_upload(size, &same, status, code);
            assert!(result.is_ok(), "{size}, {status}: {:?}", result.err());
        }
        for (stored, status, code) in [
            (&other, "409 Conflict", "ERR_CONFLICT"),
            (&other, "404 Not Found", "ERR_NOT_FOUND"),
            (&same, "401 Unauthorized", "ERR_UNAUTHORIZED"),
            (&same, "413 Payload Too Large", "ERR_TOO_LARGE"),
            (&same, "507 Insufficient Storage", "ERR_QUOTA_EXCEEDED"),
        ] {
            let error = refused_upload(size, stored, status, code).err();
            assert!(
                matches!(&error, Some(FfiError::Http { code: got, .. }) if got == code),
                "{size}, {status}: {error:?}"
            );
        }
    }
}

#[test]
fn a_cancelled_upload_does_not_block_the_next_one() {
    let store = Arc::new(Store::default());
    let server = store.clone();
    let stop = Stop::when_told();
    let cancel = stop.clone();
    let client = serve(move |request| {
        if request.is("PUT /v1/uploads/u1/parts/") && cancel.progress(0, 0) {
            cancel.now();
            return Reply::Stall(Vec::new());
        }
        if request.is("DELETE /v1/uploads/u1 ") {
            // Busy with a part. The server drops the request if the client does not wait.
            thread::sleep(Duration::from_secs(6));
            if !request.client_is_waiting() {
                return Reply::Stall(Vec::new());
            }
        }
        Reply::Send(server.answer(request))
    });

    let first = source(LARGE);
    let upload =
        client.upload_with_progress("file.bin".into(), first.path.clone(), None, stop.observer());
    assert_cancelled(upload, &stop);

    let edited = source(LARGE + 1);
    let next = client.upload_file("file.bin".into(), edited.path.clone(), None);
    let item = next.expect("the first upload blocks the path").item;
    assert_eq!(item.sha256, store.saved());
}

/// Cancels an upload whose session the server does not drop, because it answers with `refuse`
/// instead for as long as that returns something. Then uploads `next` bytes and returns the time.
fn upload_after_a_failed_drop(
    refuse: impl Fn() -> Option<Reply> + Send + Sync + 'static,
    next: usize,
) -> Duration {
    let store = Arc::new(Store::default());
    let server = store.clone();
    let stop = Stop::when_told();
    let cancel = stop.clone();
    let client = serve(move |request| {
        if request.is("PUT /v1/uploads/u1/parts/") && cancel.progress(0, 0) {
            cancel.now();
            return Reply::Stall(Vec::new());
        }
        if request.is("DELETE /v1/uploads/u1 ")
            && let Some(reply) = refuse()
        {
            return reply;
        }
        Reply::Send(server.answer(request))
    });
    let first = source(LARGE);
    let upload =
        client.upload_with_progress("file.bin".into(), first.path.clone(), None, stop.observer());
    assert_cancelled(upload, &stop);

    let edited = source(next);
    let started = Instant::now();
    let next = client.upload_file("file.bin".into(), edited.path.clone(), None);
    let item = next.expect("the first upload blocks the path").item;
    assert_eq!(item.sha256, store.saved());
    started.elapsed()
}

#[test]
fn a_session_that_the_server_refused_to_drop_is_dropped_later() {
    // Signed out for a moment.
    let refused = Once::new();
    let refuse = move || {
        let mut reply = None;
        refused.call_once(|| {
            reply = Some(Reply::Send(refusal("401 Unauthorized", "ERR_UNAUTHORIZED")));
        });
        reply
    };
    upload_after_a_failed_drop(refuse, LARGE + 1);
}

#[test]
fn a_session_that_cannot_be_dropped_does_not_hold_up_the_next_upload_for_long() {
    let took = upload_after_a_failed_drop(|| Some(Reply::Stall(Vec::new())), SMALL);
    assert!(took < Duration::from_secs(10), "{took:?}");
}

/// Applies `change` to the source when the first part arrives. Every reply waits for it, so the
/// rest of the file is read afterwards.
fn upload_while_changing(
    change: impl Fn(&Path) + Send + Sync + 'static,
) -> (Result<UploadResult, FfiError>, Arc<Store>) {
    let source = source(LARGE);
    let changing = source.path.clone();
    let changed = Once::new();
    let store = Arc::new(Store::default());
    let server = store.clone();
    let client = serve(move |request| {
        if request.is("PUT /v1/uploads/u1/parts/") {
            changed.call_once(|| change(Path::new(&changing)));
        }
        Reply::Send(server.answer(request))
    });
    let result = client.upload_file("file.bin".into(), source.path.clone(), None);
    (result, store)
}

fn assert_rejected((result, store): (Result<UploadResult, FfiError>, Arc<Store>)) {
    let error = result.err();
    assert!(
        matches!(&error, Some(FfiError::Http { status: 409, code, retryable: true, .. }) if code == "ERR_SOURCE_CHANGED"),
        "{error:?}"
    );
    assert_eq!(store.saved(), None, "nothing may be committed");
    let left = *store.session.lock().expect("session");
    assert!(!left, "the parts must be dropped");
}

fn overwrite(path: &Path) {
    let size = std::fs::metadata(path).expect("metadata").len();
    let mut file = open_for_writing(path);
    file.write_all(&vec![b'B'; size as usize]).expect("write");
}

fn append(path: &Path) {
    let mut options = std::fs::OpenOptions::new();
    let mut file = options.append(true).open(path).expect("open source");
    file.write_all(b"more").expect("append");
}

/// Hides the edit from a check that looks only at the length and the modification time.
fn overwrite_keeping_the_time(path: &Path) {
    let modified = std::fs::metadata(path).expect("metadata").modified();
    overwrite(path);
    set_modified(path, modified.expect("modification time"));
}

#[test]
fn a_file_overwritten_during_its_upload_is_not_committed() {
    assert_rejected(upload_while_changing(overwrite));
}

#[test]
fn an_edit_that_restores_the_modification_time_is_not_committed() {
    assert_rejected(upload_while_changing(overwrite_keeping_the_time));
}

#[test]
fn a_file_that_grows_during_its_upload_is_not_committed() {
    assert_rejected(upload_while_changing(append));
}

#[test]
fn a_file_that_shrinks_during_its_upload_is_retried() {
    assert_rejected(upload_while_changing(|path| {
        open_for_writing(path).set_len(1).expect("truncate");
    }));
}

#[test]
fn a_change_that_leaves_the_content_alone_does_not_stop_the_upload() {
    // Finder tags, permissions and the like also move the change time.
    let (result, store) = upload_while_changing(|path| {
        let mut permissions = std::fs::metadata(path).expect("metadata").permissions();
        permissions.set_readonly(true);
        std::fs::set_permissions(path, permissions).expect("permissions");
    });
    assert_eq!(result.expect("upload").item.sha256, store.saved());
}

/// Edits the file at the first progress report, after it was opened and before it is read.
struct EditOnce(String, Once, fn(&Path));

impl TransferObserver for EditOnce {
    fn progress(&self, _bytes: u64, _total: u64) -> bool {
        self.1.call_once(|| (self.2)(Path::new(&self.0)));
        true
    }
}

#[test]
fn a_small_file_that_grows_before_it_is_read_is_retried() {
    let store = Arc::new(Store::default());
    let server = store.clone();
    let client = serve(move |request| Reply::Send(server.answer(request)));
    let source = source(SMALL);
    let edit = EditOnce(source.path.clone(), Once::new(), append);
    let result = client.upload_with_progress(
        "file.bin".into(),
        source.path.clone(),
        None,
        Some(Box::new(edit)),
    );
    assert_rejected((result, store));
}
