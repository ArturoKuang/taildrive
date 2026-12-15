import CoreServices
import Foundation

/// Recursive macOS FSEvents watcher for the TailDrive sync folder.
///
/// Uses `kFSEventStreamCreateFlagIgnoreSelf` so TailDrive's own writes (downloads,
/// placeholders, thumbnail xattrs) never trigger self-rescan loops, while any external
/// edit at any depth under `~/TailDrive` wakes sync within ~0.5s with 0% idle CPU.
final class FolderWatcher {
    private final class CallbackBox {
        let onChange: () -> Void
        init(_ onChange: @escaping () -> Void) { self.onChange = onChange }
    }

    private let stream: FSEventStreamRef
    private let queue: DispatchQueue

    init?(folder: URL, onChange: @escaping () -> Void) {
        let resolvedPath = folder.standardizedFileURL.resolvingSymlinksInPath().path
        let box = CallbackBox(onChange)
        let retained = Unmanaged.passRetained(box)
        var context = FSEventStreamContext(
            version: 0,
            info: retained.toOpaque(),
            retain: { ptr in
                guard let ptr else { return nil }
                _ = Unmanaged<CallbackBox>.fromOpaque(ptr).retain()
                return ptr
            },
            release: { ptr in
                guard let ptr else { return }
                Unmanaged<CallbackBox>.fromOpaque(ptr).release()
            },
            copyDescription: nil
        )

        let callback: FSEventStreamCallback = { _, info, numEvents, eventPaths, eventFlags, _ in
            guard let info else { return }
            let box = Unmanaged<CallbackBox>.fromOpaque(info).takeUnretainedValue()
            let mustRescanMask = FSEventStreamEventFlags(
                kFSEventStreamEventFlagMustScanSubDirs
                    | kFSEventStreamEventFlagUserDropped
                    | kFSEventStreamEventFlagKernelDropped
                    | kFSEventStreamEventFlagRootChanged
                    | kFSEventStreamEventFlagMount
                    | kFSEventStreamEventFlagUnmount
            )
            let rawPaths = eventPaths.assumingMemoryBound(to: UnsafePointer<CChar>.self)
            var relevant = false
            for idx in 0..<numEvents {
                if (eventFlags[idx] & mustRescanMask) != 0 {
                    relevant = true
                    break
                }
                let path = String(cString: rawPaths[idx])
                let name = (path as NSString).lastPathComponent
                if name != ".DS_Store" && name != "Icon\r" {
                    relevant = true
                    break
                }
            }
            if relevant {
                box.onChange()
            }
        }

        let paths = [resolvedPath] as CFArray
        let flags = FSEventStreamCreateFlags(
            kFSEventStreamCreateFlagFileEvents
                | kFSEventStreamCreateFlagNoDefer
                | kFSEventStreamCreateFlagIgnoreSelf
        )
        guard let stream = FSEventStreamCreate(
            kCFAllocatorDefault,
            callback,
            &context,
            paths,
            FSEventStreamEventId(kFSEventStreamEventIdSinceNow),
            0.35,
            flags
        ) else {
            retained.release()
            return nil
        }
        // FSEventStreamCreate called our context.retain; balance our initial passRetained.
        retained.release()

        let queue = DispatchQueue(label: "com.taildrive.macos.fsevents", qos: .utility)
        FSEventStreamSetDispatchQueue(stream, queue)
        guard FSEventStreamStart(stream) else {
            FSEventStreamInvalidate(stream)
            FSEventStreamRelease(stream)
            return nil
        }
        self.stream = stream
        self.queue = queue
    }

    deinit {
        FSEventStreamStop(stream)
        FSEventStreamInvalidate(stream)
        FSEventStreamRelease(stream)
    }
}
