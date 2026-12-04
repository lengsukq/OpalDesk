import Darwin
import Foundation
import os

struct ProcessResult: Sendable {
    let exitCode: Int32
    let stdout: String
    let stderr: String
}

/// Timeout-guarded, Task-cancellation-aware asynchronous runner for external CLI executables (e.g., `adb`).
enum ProcessRunner {
    static let defaultTimeoutSeconds: Double = 12.0
    private static let minimumTimeoutSeconds: Double = 0.5
    private static let sigkillGraceNs: UInt64 = 200_000_000

    private final class PipeAccumulator: Sendable {
        let lock = OSAllocatedUnfairLock<Data>(initialState: Data())

        func append(_ data: Data) {
            guard !data.isEmpty else { return }
            lock.withLock { $0.append(data) }
        }

        func string() -> String {
            let d = lock.withLock { $0 }
            return String(data: d, encoding: .utf8) ?? ""
        }
    }

    private final class RunCoordinator: Sendable {
        struct State {
            var finished: Bool = false
            var cancelledBeforeStart: Bool = false
            var process: Process?
            var timeoutTask: Task<Void, Never>?
            var stdoutReadHandle: FileHandle?
            var stderrReadHandle: FileHandle?
            var continuation: CheckedContinuation<ProcessResult, Error>?
        }

        let state = OSAllocatedUnfairLock(initialState: State())

        func install(
            process: Process,
            stdoutReadHandle: FileHandle,
            stderrReadHandle: FileHandle,
            continuation: CheckedContinuation<ProcessResult, Error>
        ) -> Bool {
            state.withLock { s in
                if s.cancelledBeforeStart || s.finished {
                    return false
                }
                s.process = process
                s.stdoutReadHandle = stdoutReadHandle
                s.stderrReadHandle = stderrReadHandle
                s.continuation = continuation
                return true
            }
        }

        func setTimeoutTask(_ task: Task<Void, Never>) {
            let shouldCancelImmediately: Bool = state.withLock { s in
                if s.finished { return true }
                s.timeoutTask = task
                return false
            }
            if shouldCancelImmediately {
                task.cancel()
            }
        }

        func finishNormal(_ result: ProcessResult) {
            let (cont, timeoutTask): (CheckedContinuation<ProcessResult, Error>?, Task<Void, Never>?) = state.withLock { s in
                guard !s.finished else { return (nil, nil) }
                s.finished = true
                let c = s.continuation
                let t = s.timeoutTask
                s.continuation = nil
                s.timeoutTask = nil
                s.process = nil
                s.stdoutReadHandle = nil
                s.stderrReadHandle = nil
                return (c, t)
            }
            timeoutTask?.cancel()
            cont?.resume(returning: result)
        }

        func finishAborting(error: Error, terminateProcess: Bool) {
            let resources: (
                cont: CheckedContinuation<ProcessResult, Error>?,
                timeoutTask: Task<Void, Never>?,
                process: Process?,
                stdout: FileHandle?,
                stderr: FileHandle?
            ) = state.withLock { s in
                if s.finished {
                    return (nil, nil, nil, nil, nil)
                }
                if s.continuation == nil && error is CancellationError {
                    s.cancelledBeforeStart = true
                    return (nil, nil, nil, nil, nil)
                }
                s.finished = true
                let c = s.continuation
                let t = s.timeoutTask
                let p = s.process
                let out = s.stdoutReadHandle
                let err = s.stderrReadHandle
                s.continuation = nil
                s.timeoutTask = nil
                s.process = nil
                s.stdoutReadHandle = nil
                s.stderrReadHandle = nil
                return (c, t, p, out, err)
            }

            resources.timeoutTask?.cancel()
            resources.stdout?.readabilityHandler = nil
            resources.stderr?.readabilityHandler = nil
            try? resources.stdout?.close()
            try? resources.stderr?.close()

            if terminateProcess, let proc = resources.process, proc.isRunning {
                let pid = proc.processIdentifier
                proc.terminate()
                if pid > 0 {
                    Task.detached(priority: .utility) {
                        try? await Task.sleep(nanoseconds: ProcessRunner.sigkillGraceNs)
                        if proc.isRunning {
                            _ = Darwin.kill(pid, SIGKILL)
                        }
                    }
                }
            }

            resources.cont?.resume(throwing: error)
        }
    }

    static func run(
        executable: String,
        arguments: [String],
        timeout: Double = defaultTimeoutSeconds
    ) async throws -> ProcessResult {
        try Task.checkCancellation()
        let commandDesc = ([executable] + arguments).joined(separator: " ")
        let coordinator = RunCoordinator()

        return try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { continuation in
                let process = Process()
                process.executableURL = URL(fileURLWithPath: executable)
                process.arguments = arguments
                var env = ProcessInfo.processInfo.environment
                if env["ADB_MDNS"] == nil { env["ADB_MDNS"] = "0" }
                if env["ADB_MDNS_OPENSCREEN"] == nil { env["ADB_MDNS_OPENSCREEN"] = "0" }
                if env["ADB_MDNS_AUTO_CONNECT"] == nil { env["ADB_MDNS_AUTO_CONNECT"] = "" }
                process.environment = env

                let stdoutPipe = Pipe()
                let stderrPipe = Pipe()
                process.standardOutput = stdoutPipe
                process.standardError = stderrPipe

                let stdoutRead = stdoutPipe.fileHandleForReading
                let stderrRead = stderrPipe.fileHandleForReading

                guard coordinator.install(
                    process: process,
                    stdoutReadHandle: stdoutRead,
                    stderrReadHandle: stderrRead,
                    continuation: continuation
                ) else {
                    try? stdoutRead.close()
                    try? stderrRead.close()
                    continuation.resume(throwing: CancellationError())
                    return
                }

                let stdoutAcc = PipeAccumulator()
                let stderrAcc = PipeAccumulator()
                attachReader(stdoutRead, into: stdoutAcc)
                attachReader(stderrRead, into: stderrAcc)

                let timeoutTask = Task.detached(priority: .utility) {
                    let ns = UInt64(max(timeout, minimumTimeoutSeconds) * 1_000_000_000)
                    do {
                        try await Task.sleep(nanoseconds: ns)
                    } catch {
                        return
                    }
                    guard !Task.isCancelled else { return }
                    OpalDeskLog.adb.warning("Process timed out after \(timeout, privacy: .public)s: \(commandDesc, privacy: .public)")
                    coordinator.finishAborting(
                        error: AdbError.commandTimedOut(command: commandDesc),
                        terminateProcess: true
                    )
                }
                coordinator.setTimeoutTask(timeoutTask)

                process.terminationHandler = { proc in
                    stdoutRead.readabilityHandler = nil
                    stderrRead.readabilityHandler = nil
                    drainRemaining(stdoutRead, into: stdoutAcc, label: "stdout")
                    drainRemaining(stderrRead, into: stderrAcc, label: "stderr")
                    try? stdoutRead.close()
                    try? stderrRead.close()
                    coordinator.finishNormal(ProcessResult(
                        exitCode: proc.terminationStatus,
                        stdout: stdoutAcc.string(),
                        stderr: stderrAcc.string()
                    ))
                }

                do {
                    try process.run()
                } catch {
                    OpalDeskLog.adb.error("Failed to launch process \(executable, privacy: .public): \(error.localizedDescription, privacy: .public)")
                    coordinator.finishAborting(
                        error: AdbError.commandFailed(
                            command: commandDesc,
                            exitCode: -1,
                            stderr: error.localizedDescription
                        ),
                        terminateProcess: false
                    )
                }
            }
        } onCancel: {
            coordinator.finishAborting(error: CancellationError(), terminateProcess: true)
        }
    }

    private static func attachReader(_ handle: FileHandle, into accumulator: PipeAccumulator) {
        handle.readabilityHandler = { fh in
            let chunk = fh.availableData
            if chunk.isEmpty {
                fh.readabilityHandler = nil
            } else {
                accumulator.append(chunk)
            }
        }
    }

    private static func drainRemaining(_ handle: FileHandle, into accumulator: PipeAccumulator, label: String) {
        do {
            if let tail = try handle.readToEnd() {
                accumulator.append(tail)
            }
        } catch {
            OpalDeskLog.adb.debug("Pipe tail drain (\(label, privacy: .public)) ended with error: \(error.localizedDescription, privacy: .public)")
        }
    }
}
