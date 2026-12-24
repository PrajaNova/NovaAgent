import Foundation
#if canImport(FlutterMacOS)
import FlutterMacOS
#elseif canImport(Flutter)
import Flutter
#endif

/// A NovaHost error: Dart sees `PlatformException(code, message)`.
struct HostError: Error {
    let code: String
    let message: String

    static func badArgs(_ message: String) -> HostError { HostError(code: "badArgs", message: message) }
}

typealias HostArgs = [String: Any]
/// A method: called on the main thread; `done` takes the result (or a `HostError`) exactly once.
typealias HostMethod = @MainActor (HostArgs, @escaping @MainActor (Result<Any?, Error>) -> Void) -> Void
/// A watched topic: starts sending on `emit` and returns what stops it.
typealias HostTopic = @MainActor (HostArgs, @escaping @MainActor (Any?) -> Void) -> HostCancel

final class HostCancel {
    private var onCancel: (() -> Void)?
    init(_ onCancel: @escaping () -> Void) { self.onCancel = onCancel }
    func cancel() {
        onCancel?()
        onCancel = nil
    }
}

/// One area of NovaHost: its methods and watchable topics (apps/flutter/SPEC.md).
@MainActor
protocol HostBridge: AnyObject {
    var methods: [String: HostMethod] { get }
    var topics: [String: HostTopic] { get }
}

/// What a platform doesn't have: `{supported: false}` (SPEC "Errors").
let unsupported: [String: Any] = ["supported": false]

/// Wraps a synchronous method body.
func sync(_ body: @escaping @MainActor (HostArgs) throws -> Any?) -> HostMethod {
    { args, done in
        do { done(.success(try body(args))) } catch { done(.failure(error)) }
    }
}

/// Wraps an async method body (it starts on the main actor).
func async(_ body: @escaping @MainActor (HostArgs) async throws -> Any?) -> HostMethod {
    { args, done in
        Task { @MainActor in
            do { done(.success(try await body(args))) } catch { done(.failure(error)) }
        }
    }
}

/**
 The `nova/host` MethodChannel and `nova/host/events` EventChannel, the same protocol as Android's
 `NovaHostChannel.kt`: `watch({topic, args}) -> subId`, `unwatch({subId})`, and each event `{topic, sub, data}`.
 A topic is only running while it is watched and Dart listens. Everything runs on the main thread.
 */
@MainActor
final class NovaHostChannel: NSObject, FlutterStreamHandler {
    static let methodsName = "nova/host"
    static let eventsName = "nova/host/events"

    private let methodChannel: FlutterMethodChannel
    private let eventChannel: FlutterEventChannel
    private var methods: [String: HostMethod] = [:]
    private var topics: [String: HostTopic] = [:]

    private final class Sub {
        let topic: String
        let args: HostArgs
        var cancel: HostCancel?
        init(topic: String, args: HostArgs) {
            self.topic = topic
            self.args = args
        }
    }

    private var subs: [Int64: Sub] = [:]
    private var subOrder: [Int64] = []
    private var nextSub: Int64 = 1
    private var sink: FlutterEventSink?

    init(messenger: FlutterBinaryMessenger, bridges: [HostBridge]) {
        methodChannel = FlutterMethodChannel(name: Self.methodsName, binaryMessenger: messenger)
        eventChannel = FlutterEventChannel(name: Self.eventsName, binaryMessenger: messenger)
        super.init()
        for bridge in bridges {
            methods.merge(bridge.methods) { _, new in new }
            topics.merge(bridge.topics) { _, new in new }
        }
        methodChannel.setMethodCallHandler { [weak self] call, result in
            MainActor.assumeIsolated {
                self?.onMethodCall(call, result: result)
            }
        }
        eventChannel.setStreamHandler(self)
    }

    nonisolated func onListen(withArguments arguments: Any?, eventSink events: @escaping FlutterEventSink) -> FlutterError? {
        MainActor.assumeIsolated {
            sink = events
            for id in subOrder {
                if let sub = subs[id] { start(id, sub) }
            }
        }
        return nil
    }

    nonisolated func onCancel(withArguments arguments: Any?) -> FlutterError? {
        MainActor.assumeIsolated {
            sink = nil
            for sub in subs.values {
                sub.cancel?.cancel()
                sub.cancel = nil
            }
        }
        return nil
    }

    private func onMethodCall(_ call: FlutterMethodCall, result: @escaping FlutterResult) {
        let args = (call.arguments as? [String: Any]) ?? [:]
        switch call.method {
        case "watch", "host.watch":
            guard let topic = args["topic"] as? String, topics[topic] != nil else {
                // A topic this platform doesn't have.
                result(unsupported)
                return
            }
            let id = nextSub
            nextSub += 1
            let sub = Sub(topic: topic, args: (args["args"] as? [String: Any]) ?? [:])
            subs[id] = sub
            subOrder.append(id)
            if sink != nil { start(id, sub) }
            result(NSNumber(value: id))
            return
        case "unwatch", "host.unwatch":
            if let id = (args["subId"] as? NSNumber)?.int64Value ?? Int64("\(args["subId"] ?? "")") {
                subs.removeValue(forKey: id)?.cancel?.cancel()
                subOrder.removeAll { $0 == id }
            }
            result(nil)
            return
        default:
            break
        }
        guard let method = methods[call.method] else {
            result(unsupported)
            return
        }
        var answered = false
        method(args) { outcome in
            guard !answered else { return }
            answered = true
            switch outcome {
            case .success(let value):
                result(HostValue.wire(value))
            case .failure(let error as HostError):
                result(FlutterError(code: error.code, message: error.message, details: nil))
            case .failure(let error):
                result(FlutterError(code: "failed", message: "\(error)", details: nil))
            }
        }
    }

    private func start(_ id: Int64, _ sub: Sub) {
        guard sub.cancel == nil, let topic = topics[sub.topic] else { return }
        sub.cancel = topic(sub.args) { [weak self, weak sub] data in
            guard let self, let sub, self.subs[id] === sub, let sink = self.sink else { return }
            sink(["topic": sub.topic, "sub": NSNumber(value: id), "data": HostValue.wire(data)])
        }
    }
}

/// A value many watchers see: each new watcher gets the current value first, then every change.
@MainActor
final class HostSubject<T> {
    private(set) var value: T
    private var listeners: [Int: (T) -> Void] = [:]
    private var nextId = 0

    init(_ value: T) { self.value = value }

    func send(_ newValue: T) {
        value = newValue
        for listener in listeners.values { listener(newValue) }
    }

    /// Calls `listener` now and on every change, until the returned cancel.
    func observe(_ listener: @escaping (T) -> Void) -> HostCancel {
        let id = nextId
        nextId += 1
        listeners[id] = listener
        listener(value)
        return HostCancel { [weak self] in
            MainActor.assumeIsolated { _ = self?.listeners.removeValue(forKey: id) }
        }
    }

    /// A topic that sends `encode(value)` for every value.
    func topic(_ encode: @escaping (T) -> Any?) -> HostTopic {
        { _, emit in self.observe { emit(encode($0)) } }
    }
}

// MARK: - Args

extension Dictionary where Key == String, Value == Any {
    func str(_ key: String) throws -> String {
        guard let v = self[key] as? String else { throw HostError.badArgs("Missing \(key)") }
        return v
    }

    func strOrNil(_ key: String) -> String? { self[key] as? String }

    func int64(_ key: String) throws -> Int64 {
        guard let v = int64OrNil(key) else { throw HostError.badArgs("Missing \(key)") }
        return v
    }

    /// A number, or a string holding one (Dart sends turn ids as strings).
    func int64OrNil(_ key: String) -> Int64? {
        if let n = self[key] as? NSNumber { return n.int64Value }
        if let s = self[key] as? String { return Int64(s.trimmingCharacters(in: .whitespacesAndNewlines)) }
        return nil
    }

    func double(_ key: String) -> Double? {
        if let n = self[key] as? NSNumber { return n.doubleValue }
        if let s = self[key] as? String { return Double(s) }
        return nil
    }

    func bool(_ key: String) throws -> Bool {
        guard let v = self[key] as? Bool else { throw HostError.badArgs("Missing \(key)") }
        return v
    }

    func map(_ key: String) -> [String: Any]? { self[key] as? [String: Any] }
}

// MARK: - Wire values

enum HostValue {
    /// Turns a Swift value into what StandardMessageCodec sends: nil → NSNull inside collections, every integer
    /// as a 64-bit number, so maps compare equal however they were built.
    static func wire(_ value: Any?) -> Any? {
        guard let value else { return nil }
        switch value {
        case let v as NSNull: return v
        case let v as String: return v
        case let v as Bool: return NSNumber(value: v)
        case let v as Int: return NSNumber(value: Int64(v))
        case let v as Int32: return NSNumber(value: Int64(v))
        case let v as Int64: return NSNumber(value: v)
        case let v as UInt32: return NSNumber(value: Int64(v))
        case let v as UInt64: return NSNumber(value: Int64(clamping: v))
        case let v as Double: return NSNumber(value: v)
        case let v as Float: return NSNumber(value: Double(v))
        case let v as Data: return FlutterStandardTypedData(bytes: v)
        case let v as [String: Any?]:
            var out: [String: Any] = [:]
            for (k, item) in v { out[k] = wire(item) ?? NSNull() }
            return out
        case let v as [String: Any]:
            var out: [String: Any] = [:]
            for (k, item) in v { out[k] = wire(item) ?? NSNull() }
            return out
        case let v as [Any?]:
            return v.map { wire($0) ?? NSNull() }
        case let v as [Any]:
            return v.map { wire($0) ?? NSNull() }
        default:
            return value
        }
    }

    /// Deep equality of two wire values.
    static func same(_ a: Any?, _ b: Any?) -> Bool {
        switch (a, b) {
        case (nil, nil): return true
        case let (x as NSObject, y as NSObject): return x.isEqual(y)
        default: return false
        }
    }
}

/// Monotonic milliseconds for the confirm-card arm (`shownAtMs`), like Android's `permissionClockMs`.
func permissionClockMs() -> Int64 {
    Int64(ProcessInfo.processInfo.systemUptime * 1000)
}

/// Wall-clock milliseconds since 1970.
func nowMs() -> Int64 {
    Int64(Date().timeIntervalSince1970 * 1000)
}
