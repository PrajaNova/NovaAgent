import Foundation
#if os(macOS)
import AppKit
#else
import UIKit
#endif

/// `app.*`, `settings.*`, `memory.*`, `skills.list`, `hosted.*`, `activity.list`, files.
@MainActor
final class AppBridge: HostBridge {
    private let engine: NovaEngine
    /// `{resumed}`: the app is in front.
    let lifecycle = HostSubject<[String: Any]>(["resumed": true])

    init(engine: NovaEngine) { self.engine = engine }

    var methods: [String: HostMethod] {
        let e = engine
        return [
            "app.bootstrap": sync { _ in
                let info = Bundle.main.infoDictionary
                return [
                    "onboardingDone": e.settings.onboardingDone,
                    "settings": e.settings.snapshot(),
                    "platform": PlatformSupport.name,
                    "sdk": Int64(ProcessInfo.processInfo.operatingSystemVersion.majorVersion),
                    "totalRamBytes": MacMemory.totalBytes(),
                    "appVersion": info?["CFBundleShortVersionString"] as? String ?? "",
                    "storeErrors": e.storeErrors,
                ]
            },
            "app.finishOnboarding": sync { _ in e.settings.onboardingDone = true; return nil },
            // No runtime permissions to ask at startup and no screen control on Apple.
            "app.startupCheck": sync { _ in ["missingRuntime": [String](), "showScreenControlPrompt": false] },
            "app.requestStartupPermissions": sync { _ in ["granted": [String: Any]()] },
            "app.dismissScreenControlPrompt": sync { _ in nil },
            "app.licenses": sync { _ in
                [
                    [
                        "name": "bge-small-en-v1.5 (BAAI)",
                        "license": "MIT",
                        "text": """
                        On-device embedding model for tool search.
                        Source: https://huggingface.co/BAAI/bge-small-en-v1.5 (GGUF: https://huggingface.co/ggml-org/bge-small-en-v1.5-Q8_0-GGUF)

                        MIT License — Copyright (c) BAAI

                        Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated documentation files (the "Software"), to deal in the Software without restriction, including without limitation the rights to use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of the Software, and to permit persons to whom the Software is furnished to do so, subject to the following conditions:

                        The above copyright notice and this permission notice shall be included in all copies or substantial portions of the Software.

                        THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
                        """,
                    ],
                ]
            },
            "settings.get": sync { _ in e.settings.snapshot() },
            "settings.set": sync { a in try e.settings.set(try a.str("key"), a["value"]); return nil },
            "settings.dismissTalkHint": sync { _ in try e.settings.set("talkHintShown", true); return nil },
            "memory.forget": sync { a in
                _ = try? e.memoryStore?.delete(key: try a.str("key"))
                e.dataChanged(.memory)
                return nil
            },
            "memory.add": sync { a in
                try Self.addMemory(engine: e, text: try a.str("text"))
                return nil
            },
            "skills.list": sync { _ in
                e.chat.skills.map { ["id": $0.id, "name": $0.name, "description": $0.description, "tools": $0.tools] }
            },
            "contacts.names": async { _ in
                try await AppleContacts.names()
            },
            "hosted.get": sync { _ in
                ["url": e.settings.hostedUrl, "model": e.settings.hostedModel, "hasKey": Keychain.get(Keychain.hostedApiKey) != nil]
            },
            "hosted.save": sync { a in
                let url = try a.str("url").trimmingCharacters(in: .whitespacesAndNewlines)
                let model = try a.str("model").trimmingCharacters(in: .whitespacesAndNewlines)
                if url.isEmpty || model.isEmpty { throw HostError.badArgs("Enter both a server URL and model name") }
                if a.keys.contains("apiKey") {
                    Keychain.set(a.strOrNil("apiKey"), for: Keychain.hostedApiKey)
                }
                e.settings.hostedUrl = url
                e.settings.hostedModel = model
                return nil
            },
            "hosted.remove": sync { _ in
                Keychain.delete(Keychain.hostedApiKey)
                e.settings.hostedUrl = ""
                e.settings.hostedModel = ""
                try? e.chatsStore?.resetHostedChats()
                if e.chat.chatBrain == "hosted" { e.chat.setBrain("phone") }
                e.chat.refreshChats()
                return nil
            },
            "perm.status": async { _ in
                await ApplePermissions.status()
            },
            "perm.request": async { a in
                await ApplePermissions.request(try a.str("permission"))
            },
            "activity.list": async { a in
                let limit = Int(max(1, min(a.int64OrNil("limit") ?? 50, 500)))
                let before = a.int64OrNil("before")
                let traces = e.tracesStore
                let turns = await Task.detached {
                    (try? traces?.recentTurns(limit: ActivityRows.maxTurns)) ?? []
                }.value
                let chats = (try? e.chatsStore?.allChats()) ?? []
                let rules = e.rules.all().map { task in
                    let trimmed = task.name.trimmingCharacters(in: .whitespacesAndNewlines)
                    let title = trimmed.isEmpty ? e.core.describeRule(record: task) : trimmed
                    return ActivityRows.Rule(id: task.id, title: title.isEmpty ? task.request : title, runs: e.rules.runs(task.id))
                }
                return ActivityRows.build(turns: turns, chats: chats, rules: rules, limit: limit, before: before)
            },
            "files.open": sync { a in
                ["ok": PlatformSupport.open(URL(fileURLWithPath: try a.str("path")))]
            },
            "files.share": sync { a in
                ["ok": AppleShare.shareFile(path: try a.str("path"))]
            },
            "text.share": sync { a in
                AppleShare.shareText(try a.str("text"))
                return nil
            },
            "files.thumbnail": async { a in
                let path = try a.str("path")
                let maxPx = Int(a.int64OrNil("maxPx") ?? 512)
                return await Task.detached { Self.thumbnail(path: path, maxPx: maxPx) }.value
            },
            "perm.openSettings": sync { a in
                let page = try a.str("page")
                guard page == "appDetails" else { return unsupported }
                _ = MicPermission.openSystemSettings()
                return nil
            },
        ]
    }

    var topics: [String: HostTopic] {
        let e = engine
        return [
            "settings": e.settings.subject.topic { $0 },
            "memory.list": e.memoryVersion.topic { _ in
                ((try? e.memoryStore?.all()) ?? [])
                    .sorted { $0.updatedAt > $1.updatedAt }
                    .map { ["key": $0.key, "text": $0.text, "updatedAt": $0.updatedAt] }
            },
            "perm.status": { _, emit in
                var last: [String: Any]?
                var active = true
                let emitCurrent: @MainActor () -> Void = {
                    Task { @MainActor in
                        let status = await ApplePermissions.status()
                        let wired = HostValue.wire(status)
                        guard active, !HostValue.same(HostValue.wire(last), wired) else { return }
                        last = status
                        emit(status)
                    }
                }
                var first = true
                let cancel = self.lifecycle.observe { value in
                    if first {
                        first = false
                        emitCurrent()
                    } else if (value["resumed"] as? Bool) == true {
                        emitCurrent()
                    }
                }
                return HostCancel {
                    active = false
                    cancel.cancel()
                }
            },
            "app.lifecycle": lifecycle.topic { $0 },
        ]
    }

    /// Android `ChatMemory.add`: one fact, keyed by its first topic word, never a duplicate.
    static func addMemory(engine e: NovaEngine, text: String) throws {
        let fact = String(text.trimmingCharacters(in: .whitespacesAndNewlines).replacingOccurrences(of: "\n", with: " ").prefix(300))
        guard !fact.isEmpty, let store = e.memoryStore else { return }
        let saved = (try? store.all()) ?? []
        if saved.contains(where: { $0.text.caseInsensitiveCompare(fact) == .orderedSame }) { return }
        let base = MacMemoryContext.topicStems(fact, core: e.core).sorted().first ?? "fact"
        var key = base
        var n = 2
        let keys = Set(saved.map(\.key))
        while keys.contains(key) {
            key = "\(base)_\(n)"
            n += 1
        }
        do {
            try store.save(key: key, text: fact, updatedAt: nowMs())
        } catch {
            throw HostError(code: "failed", message: "\(error)")
        }
        e.dataChanged(.memory)
    }

    nonisolated static func thumbnail(path: String, maxPx: Int) -> [String: Any] {
        let url = URL(fileURLWithPath: path)
        guard FileManager.default.isReadableFile(atPath: path) else { return ["status": "invalid"] }
        if let size = (try? FileManager.default.attributesOfItem(atPath: path)[.size] as? NSNumber)?.int64Value,
           size > 64 * 1024 * 1024 {
            return ["status": "tooLarge"]
        }
        let side = CGFloat(max(16, min(maxPx, 2048)))
        #if os(macOS)
        guard let image = NSImage(contentsOf: url), image.size.width > 0, image.size.height > 0 else { return ["status": "invalid"] }
        let scale = min(1, side / max(image.size.width, image.size.height))
        let target = NSSize(width: image.size.width * scale, height: image.size.height * scale)
        guard let rep = NSBitmapImageRep(
            bitmapDataPlanes: nil, pixelsWide: Int(target.width), pixelsHigh: Int(target.height),
            bitsPerSample: 8, samplesPerPixel: 4, hasAlpha: true, isPlanar: false,
            colorSpaceName: .deviceRGB, bytesPerRow: 0, bitsPerPixel: 0
        ) else { return ["status": "invalid"] }
        NSGraphicsContext.saveGraphicsState()
        NSGraphicsContext.current = NSGraphicsContext(bitmapImageRep: rep)
        image.draw(in: NSRect(origin: .zero, size: target))
        NSGraphicsContext.restoreGraphicsState()
        guard let data = rep.representation(using: .jpeg, properties: [.compressionFactor: 0.85]) else {
            return ["status": "invalid"]
        }
        return ["status": "ok", "bytes": data]
        #else
        guard let image = UIImage(contentsOfFile: url.path), image.size.width > 0 else { return ["status": "invalid"] }
        let scale = min(1, side / max(image.size.width, image.size.height))
        let target = CGSize(width: image.size.width * scale, height: image.size.height * scale)
        let out = UIGraphicsImageRenderer(size: target).image { _ in image.draw(in: CGRect(origin: .zero, size: target)) }
        guard let data = out.jpegData(compressionQuality: 0.85) else { return ["status": "invalid"] }
        return ["status": "ok", "bytes": data]
        #endif
    }
}

/// `activity.list` rows (apps/flutter/SPEC.md "As built on Apple"), mirroring Android `ActivityRows.kt`:
/// - Turn rows: `{atMs, kind:"turn", source:"chat"|"bubble", title, result, steps, chatId?}`.
/// - Rule rows: `{atMs, kind:"rule", source:"rule", title, result, text, ruleId, steps}`.
enum ActivityRows {
    static let maxTurns: UInt32 = 200
    private static let matchWindowMs: Int64 = 10 * 60 * 1000
    // On Apple `RulesScheduler.runNow` captures `startMs` just before `runTurn` records `startedAtMs`.
    private static let matchSlackMs: Int64 = 5_000

    struct Rule {
        let id: Int64
        let title: String
        let runs: [RunRecord]
    }

    private struct TurnKey: Hashable {
        let turnId: Int64
        let startedAtMs: Int64
    }

    static func source(_ turnSource: String) -> String {
        switch turnSource {
        case "bubble": return "bubble"
        case "task": return "rule"
        default: return "chat"
        }
    }

    static func result(_ status: String) -> String {
        switch status {
        case "ok": return "Done"
        case "cancelled": return "Stopped"
        default: return "Failed"
        }
    }

    static func build(
        turns: [TurnSummary],
        chats: [ChatRecord],
        rules: [Rule],
        limit: Int,
        before: Int64?
    ) -> [[String: Any]] {
        let userTurns = turns.filter { $0.source != "task" }
        var chatOf: [TurnKey: String] = [:]
        for c in chats {
            if let best = userTurns
                .filter({ $0.startedAtMs <= c.updatedAt && $0.startedAtMs > c.updatedAt - matchWindowMs })
                .max(by: { $0.startedAtMs < $1.startedAtMs }) {
                let key = TurnKey(turnId: best.turnId, startedAtMs: best.startedAtMs)
                if chatOf[key] == nil {
                    chatOf[key] = c.id
                }
            }
        }

        var rows: [[String: Any]] = []
        for t in userTurns {
            var row: [String: Any] = [
                "atMs": t.startedAtMs,
                "kind": "turn",
                "source": source(t.source),
                "title": t.input,
                "result": result(t.status),
                "steps": t.steps,
            ]
            if let chatId = chatOf[TurnKey(turnId: t.turnId, startedAtMs: t.startedAtMs)] {
                row["chatId"] = chatId
            }
            rows.append(row)
        }

        let ruleTurns = turns.filter { $0.source == "task" }
        for rule in rules {
            for r in rule.runs {
                let turn = ruleTurns
                    .filter {
                        let dt = $0.startedAtMs - r.atMs
                        return dt <= matchSlackMs && dt > -matchWindowMs
                    }
                    .min(by: { abs($0.startedAtMs - r.atMs) < abs($1.startedAtMs - r.atMs) })
                let fallbackSteps = r.text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? [] : [r.text]
                rows.append([
                    "atMs": r.atMs,
                    "kind": "rule",
                    "source": "rule",
                    "title": rule.title,
                    "result": r.result,
                    "text": r.text,
                    "ruleId": rule.id,
                    "steps": turn?.steps ?? fallbackSteps,
                ])
            }
        }

        let clampedLimit = max(1, min(limit, 500))
        return Array(
            rows
                .filter { row in
                    guard let before else { return true }
                    return (row["atMs"] as? Int64 ?? 0) < before
                }
                .sorted { ($0["atMs"] as? Int64 ?? 0) > ($1["atMs"] as? Int64 ?? 0) }
                .prefix(clampedLimit)
        )
    }
}

/// `chat.*` and `allowList.*` over the one `ChatController`.
@MainActor
final class ChatBridge: HostBridge {
    private let engine: NovaEngine

    init(engine: NovaEngine) { self.engine = engine }

    var methods: [String: HostMethod] {
        let e = engine
        let chat = e.chat!
        return [
            "chat.setQuery": sync { a in chat.setQuery(a.strOrNil("text") ?? ""); return nil },
            "chat.submit": sync { a in
                ["turnId": chat.submit(a.strOrNil("text")).map { $0 as Any } ?? NSNull()]
            },
            "chat.stop": sync { a in chat.cancelCard(turnId: try a.int64("turnId")); return nil },
            "chat.cancelCard": sync { a in chat.cancelCard(turnId: try a.int64("turnId")); return nil },
            "chat.confirm": sync { a in
                chat.confirm(turnId: try a.int64("turnId"), cardId: try a.str("cardId"), choice: a.strOrNil("choice") ?? "once")
            },
            "chat.retry": sync { a in chat.retry(turnId: try a.int64("turnId")); return nil },
            "chat.failureAction": sync { a in try chat.failureAction(try a.str("action")); return nil },
            "chat.setBrain": sync { a in chat.setBrain(try a.str("brain")); return nil },
            "chat.new": sync { _ in
                e.voiceInstance?.stop()
                chat.newChat()
                return nil
            },
            "chat.open": sync { a in chat.open(try a.str("chatId")); return nil },
            "chat.delete": sync { a in chat.delete(a.strOrNil("chatId")); return nil },
            "chat.search": sync { a in chat.search(a.strOrNil("q") ?? "") },
            "allowList.list": sync { _ in
                ((try? e.allowListStore?.allowListList()) ?? []).map {
                    ["key": $0.key, "tool": $0.tool, "target": $0.target, "label": $0.label]
                }
            },
            "allowList.remove": sync { a in
                _ = try? e.allowListStore?.allowListRemove(key: try a.str("key"))
                return nil
            },
            "attach.pick": async { a in
                let source = try a.str("source")
                let picked: PickedItem
                switch source {
                case "photo":
                    picked = await ApplePicker.pickPhoto()
                case "file":
                    picked = await ApplePicker.pickFile()
                case "camera":
                    #if os(iOS)
                    picked = await ApplePicker.takePhoto()
                    #else
                    return unsupported
                    #endif
                default:
                    throw HostError.badArgs("Unknown source")
                }
                if case .cancelled = picked { return ["picked": false] }
                chat.attach(picked)
                return ["picked": true]
            },
            "attach.remove": sync { _ in chat.removeAttachment(); return nil },
            "attach.summarise": sync { _ in chat.summariseAttachment(); return nil },
            // No contact or permission cards on Apple: the tools that need them aren't there.
            "chat.pickContact": sync { _ in throw HostError(code: "refused", message: "NOT_ACTIONABLE") },
            "chat.requestPermission": sync { _ in throw HostError(code: "refused", message: "NOT_ACTIONABLE") },
        ]
    }

    var topics: [String: HostTopic] {
        let chat = engine.chat!
        return [
            "chat.state": { _, emit in Self.chatState(chat, emit: emit) },
            "chat.inputReset": chat.inputResets.topic { ["seq": Int64($0)] },
            "chat.list": chat.chats.topic { $0 },
            "nav.openModels": chat.openModels.topic(),
        ]
    }

    /// The full state first, then `{order, upserts}` with only the changed items; each watch has its own diff.
    static func chatState(_ chat: ChatController, emit: @escaping @MainActor (Any?) -> Void) -> HostCancel {
        var last: [String: Any]?
        return chat.changes.observe { _ in
            let items = chat.items()
            var encoded: [String: Any] = [:]
            for item in items { encoded[item.key] = HostValue.wire(item.value) }
            var out = chat.header()
            if let prev = last {
                out["order"] = items.map(\.key)
                out["upserts"] = items.compactMap { item -> Any? in
                    HostValue.same(prev[item.key], encoded[item.key]) ? nil : encoded[item.key]
                }
            } else {
                out["items"] = items.map { encoded[$0.key] as Any }
            }
            last = encoded
            emit(out)
        }
    }
}

/// `models.*`, `hf.*` and `hfToken.*`. Tokens only go in; Dart sees `hasToken` / `isSet`.
@MainActor
final class ModelsBridge: HostBridge {
    private let engine: NovaEngine
    let hf: HfCatalog
    private let prompt = HostSubject<Any?>(nil)

    init(engine: NovaEngine) {
        self.engine = engine
        self.hf = HfCatalog(net: engine.net)
    }

    var methods: [String: HostMethod] {
        let m = engine.models
        let hf = self.hf
        return [
            "models.download": sync { a in m.download(id: try a.str("id")); return nil },
            "models.cancel": sync { a in m.cancelDownload(id: try a.str("id")); return nil },
            "models.delete": sync { a in m.delete(id: try a.str("id")); return nil },
            "models.use": sync { a in m.use(id: try a.str("id")); return nil },
            "models.load": sync { a in m.load(id: try a.str("id")); return nil },
            // Apple never raises a download prompt (no metered or low-space prompt), so these have nothing to do.
            "models.confirmPrompt": sync { _ in nil },
            "models.dismissPrompt": sync { _ in nil },
            "models.confirmRemove": sync { _ in nil },
            "models.add": sync { a in
                m.add(
                    url: try a.str("url"),
                    name: a.strOrNil("name"),
                    token: a.strOrNil("token"),
                    minRamGb: a.double("minRamGb"),
                    sizeBytes: a.int64OrNil("sizeBytes"),
                    sha256: a.strOrNil("sha256"),
                    maxContextTokens: a.int64OrNil("maxContextTokens").map { Int32(clamping: $0) }
                )
            },
            "models.edit": sync { a in try m.edit(id: try a.str("id"), name: try a.str("name"), token: a.map("token")); return nil },
            "models.remove": sync { a in m.remove(id: try a.str("id")); return nil },
            "models.options.get": sync { a in try m.options(id: try a.str("id")) },
            "models.options.set": sync { a in
                try m.setOptions(
                    id: try a.str("id"),
                    contextTokens: Int32(clamping: try a.int64("contextTokens")),
                    cpu: try a.bool("cpu"),
                    temperature: a.double("temperature") ?? ModelsController.defaultTemperature,
                    thinkingTokens: Int32(clamping: a.int64OrNil("thinkingTokens") ?? 0)
                )
                return nil
            },
            "models.memoryCheck": sync { a in
                try m.checkMemory(
                    id: try a.str("id"),
                    contextTokens: Int32(clamping: try a.int64("contextTokens")),
                    sizeBytes: a.int64OrNil("sizeBytes")
                )
            },
            "hf.ensureLoaded": sync { _ in hf.ensureLoaded(); return nil },
            "hf.refresh": sync { _ in hf.refresh(); return nil },
            "hf.loadMore": sync { _ in hf.loadMore(); return nil },
            "hf.search": sync { a in
                hf.search(HfCatalog.Query(
                    text: a.strOrNil("text") ?? "",
                    sort: a.strOrNil("sort") ?? "Trending",
                    author: a.strOrNil("author"),
                    maxParameters: a.int64OrNil("maxParameters"),
                    recommendedOnly: a["recommendedOnly"] as? Bool ?? false
                ))
                return nil
            },
            "hf.chooseFile": sync { a in hf.chooseFile(id: try a.str("id"), fileName: try a.str("fileName")); return nil },
            "hf.lookupRepo": async { a in await hf.lookupRepo(try a.str("repoId")) },
            "hf.fetchFileInfo": async { a in await hf.fetchFileInfo(try a.str("id")) },
            "hf.prefetchFileInfo": sync { a in hf.prefetch((a["ids"] as? [String]) ?? []); return nil },
            "hfToken.set": sync { a in hf.setToken(a.strOrNil("token")); return nil },
        ]
    }

    var topics: [String: HostTopic] {
        let m = engine.models
        return [
            "models.rows": m.rows.topic { $0 },
            "models.slot": m.slotSubject.topic { $0 },
            "models.loadingIds": m.loadingIds.topic { $0 },
            "models.prompt": prompt.topic { $0 },
            "models.notice": m.notice.topic { $0 },
            "hf.state": hf.state.topic { $0 },
            "hfToken.isSet": hf.tokenIsSet.topic { $0 },
        ]
    }
}

/// `voice.*` over `VoiceController` and `VoiceModelManager`. Wake word (`KWS_EN`) and bubble stay Android-only.
/// Watching topics never starts `VoiceController` or loads native sherpa-onnx models.
@MainActor
final class VoiceBridge: HostBridge {
    private let engine: NovaEngine

    init(engine: NovaEngine) { self.engine = engine }

    var methods: [String: HostMethod] {
        let e = engine
        return [
            "voice.tapMic": sync { _ in
                let models = e.ensureVoiceModels()
                if !models.isPackReady { return ["needsSetup": true] }
                return ["needsSetup": e.ensureVoice().tapMic()]
            },
            "voice.startTalkMode": sync { _ in
                let models = e.ensureVoiceModels()
                if !models.isPackReady { return ["needsSetup": true] }
                return ["needsSetup": e.ensureVoice().startTalkMode()]
            },
            "voice.endTalkMode": sync { _ in e.voiceInstance?.endTalkMode(); return nil },
            "voice.holdStart": sync { _ in
                if e.ensureVoiceModels().isPackReady { e.ensureVoice().holdStart() }
                return nil
            },
            "voice.holdEnd": sync { _ in e.voiceInstance?.holdEnd(); return nil },
            "voice.bargeIn": sync { _ in e.voiceInstance?.bargeIn(); return nil },
            "voice.stop": sync { _ in e.voiceInstance?.stop(); return nil },
            "voice.setMuted": sync { a in e.voiceInstance?.setMuted(try a.bool("muted")); return nil },
            "voice.clearMessage": sync { _ in e.voiceInstance?.clearMessage(); return nil },
            "voice.previewVoice": sync { _ in e.ensureVoice().previewVoice(); return nil },
            "voice.readAloud": sync { a in e.ensureVoice().readAloud(text: try a.str("text")); return nil },
            "voice.voices": sync { _ in ["count": Int64(SupertonicVoices.count)] },
            "voice.pack.download": sync { _ in e.ensureVoiceModels().downloadPack(); return nil },
            "voice.pack.delete": sync { _ in e.ensureVoiceModels().deletePack(); return nil },
            "voice.model.download": sync { a in
                let id = try Self.modelId(a)
                if id == .kwsEn { return unsupported }
                e.ensureVoiceModels().download(id: id)
                return nil
            },
            "voice.model.cancel": sync { a in
                let id = try Self.modelId(a)
                if id == .kwsEn { return unsupported }
                e.voiceModelsInstance?.cancel(id: id)
                return nil
            },
            "voice.model.delete": sync { a in
                let id = try Self.modelId(a)
                if id == .kwsEn { return unsupported }
                e.ensureVoiceModels().delete(id: id)
                return nil
            },
            "voice.setWakeWord": sync { _ in unsupported },
        ]
    }

    var topics: [String: HostTopic] {
        let e = engine
        return [
            "voice.state": { _, emit in
                var inner: HostCancel?
                let outer = e.voiceCreated.observe { _ in
                    inner?.cancel()
                    if let vc = e.voiceInstance {
                        inner = vc.stateSubject.observe { emit($0) }
                    } else {
                        emit(VoiceController.idleState)
                    }
                }
                return HostCancel {
                    inner?.cancel()
                    outer.cancel()
                }
            },
            "voice.levels": { _, emit in
                var inner: HostCancel?
                let outer = e.voiceCreated.observe { _ in
                    inner?.cancel()
                    if let vc = e.voiceInstance {
                        inner = vc.levelsSubject.observe { emit($0) }
                    } else {
                        emit(["in": 0.0, "out": 0.0])
                    }
                }
                return HostCancel {
                    inner?.cancel()
                    outer.cancel()
                }
            },
            "voice.pack": { _, emit in
                var inner: HostCancel?
                let outer = e.voiceModelsCreated.observe { _ in
                    inner?.cancel()
                    if let m = e.voiceModelsInstance {
                        inner = m.pack.observe { emit($0.encode()) }
                    } else {
                        // Safe read-only check of already-installed pack files without creating downloads.
                        let dir = e.dataDirectory.appendingPathComponent("voice", isDirectory: true)
                        let ready = VoiceModelId.pack.filter { VoiceModelManager.isReadyDir(id: $0, dir: dir.appendingPathComponent($0.rawValue.lowercased())) }.count
                        let state: VoicePackState = ready == VoiceModelId.pack.count ? .ready : (ready > 0 ? .updateAvailable : .missing)
                        emit(state.encode())
                    }
                }
                return HostCancel {
                    inner?.cancel()
                    outer.cancel()
                }
            },
            "voice.model": { a, emit in
                guard let id = try? Self.modelId(a) else {
                    emit(unsupported)
                    return HostCancel {}
                }
                if id == .kwsEn {
                    emit(["id": id.rawValue, "state": "Missing", "supported": false])
                    return HostCancel {}
                }
                let total = VoiceModelSpec.byId[id]?.approxBytes
                var inner: HostCancel?
                let outer = e.voiceModelsCreated.observe { _ in
                    inner?.cancel()
                    if let m = e.voiceModelsInstance {
                        inner = m.stateSubject(for: id).observe { emit($0.encode(id: id, knownTotal: total)) }
                    } else {
                        let dir = e.dataDirectory.appendingPathComponent("voice/\(id.rawValue.lowercased())", isDirectory: true)
                        let state: VoiceModelState = VoiceModelManager.isReadyDir(id: id, dir: dir) ? .ready(dir: dir) : .missing
                        emit(state.encode(id: id, knownTotal: total))
                    }
                }
                return HostCancel {
                    inner?.cancel()
                    outer.cancel()
                }
            },
        ]
    }

    private static func modelId(_ a: HostArgs) throws -> VoiceModelId {
        let raw = try a.str("id")
        guard let id = VoiceModelId(rawValue: raw) else {
            throw HostError.badArgs("Unknown voice model \(raw)")
        }
        return id
    }
}

/// `rules.*` over `RulesScheduler` (Rust `TasksStore` + `Core.ruleFromArgs` + `TurnBrain.runTurn`).
@MainActor
final class RulesBridge: HostBridge {
    private let engine: NovaEngine

    init(engine: NovaEngine) { self.engine = engine }

    var methods: [String: HostMethod] {
        let e = engine
        let r = e.rules!
        return [
            "rules.get": sync { a in
                guard let task = r.get(try a.int64("id")) else { return nil }
                return r.encode(task)
            },
            "rules.check": sync { a in r.check(args: a) },
            "rules.add": sync { a in
                ["id": try r.add(RulesScheduler.taskFrom(a))]
            },
            "rules.update": sync { a in
                try r.update(RulesScheduler.taskFrom(a), keepNameIfMissing: !a.keys.contains("name"))
                return nil
            },
            "rules.setEnabled": sync { a in
                try r.setEnabled(try a.int64("id"), enabled: try a.bool("enabled"))
                return nil
            },
            "rules.delete": sync { a in
                try r.delete(try a.int64("id"))
                return nil
            },
            "rules.runNow": sync { a in
                r.runNow(try a.int64("id"))
                return nil
            },
            "rules.sendWaiting": sync { a in
                guard let task = r.get(try a.int64("id")) else {
                    throw HostError(code: "notFound", message: "That rule is gone")
                }
                guard e.core.ruleActionKey(record: task) != nil else {
                    throw HostError(code: "refused", message: "This rule doesn't send anything")
                }
                return unsupported
            },
            "rules.suggested": sync { _ in RulesScheduler.suggestedRules },
            "rules.exactAlarms": sync { _ in ["allowed": true] },
        ]
    }

    var topics: [String: HostTopic] {
        let e = engine
        let r = e.rules!
        return [
            "rules.list": e.tasksVersion.topic { _ in r.all().map { r.encode($0) } },
            "rules.runs": { a, emit in
                let id = a.int64OrNil("id") ?? 0
                return e.tasksVersion.observe { _ in
                    guard let task = r.get(id) else {
                        emit([[String: Any]]())
                        return
                    }
                    emit(RulesScheduler.historyEntries(runs: r.runs(id), task: task, nowMs: nowMs()))
                }
            },
        ]
    }
}
