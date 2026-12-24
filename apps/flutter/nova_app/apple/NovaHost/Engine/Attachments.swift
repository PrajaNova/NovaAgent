import CoreGraphics
import Foundation
import PDFKit
import UniformTypeIdentifiers
#if os(macOS)
import AppKit
#else
import UIKit
#endif

/// What the user gave NovaAgent to read. `file` is a private copy in the cache; `pages` is set for PDFs.
final class Attachment: @unchecked Sendable, Equatable {
    enum Kind: String, Sendable {
        case picture = "PICTURE"
        case pdf = "PDF"
        case text = "TEXT"
    }

    let id = UUID()
    let name: String
    let kind: Kind
    let file: URL
    let pages: Int?

    init(name: String, kind: Kind, file: URL, pages: Int? = nil) {
        self.name = name
        self.kind = kind
        self.file = file
        self.pages = pages
    }

    var label: String {
        guard let pages else { return name }
        return "\(name) · \(pages) \(pages == 1 ? "page" : "pages")"
    }

    func toMap() -> [String: Any] {
        [
            "name": name,
            "kind": kind.rawValue,
            "pages": pages.map { Int64($0) } as Any? ?? NSNull(),
            "label": label,
        ]
    }

    static func == (lhs: Attachment, rhs: Attachment) -> Bool { lhs.id == rhs.id }
}

enum AttachResult: Sendable {
    case ok(Attachment)
    case failed(String)
}

struct DocPage: Sendable {
    let number: Int?
    let text: String
}

struct DocText: Sendable {
    let pages: [DocPage]
    let note: String?
}

/// Attached files: copied into the private cache, read there, and deleted when the chat is done with them.
/// Mirror of Android's `platform/attach/AttachmentStore.kt`.
final class AttachmentStore: @unchecked Sendable {
    static let maxBytes: Int64 = 40 * 1024 * 1024
    static let maxPages = 100
    static let maxChars = 200_000
    private static let minCharsPerPage = 20
    private static let maxSide: CGFloat = 2_048
    private static let jpegQuality: CGFloat = 0.92

    static let cantOpen = "I couldn't open that file."
    static let tooBig = "That file is too big. I can read files up to 40 MB."
    static let password = "That PDF has a password, so I can't read it."
    static let unsupported = "I can read pictures, PDFs and text files."
    static let cut = "This file is long, so I read only the first part of it."

    private static let textExtensions: Set<String> = ["txt", "md", "markdown", "csv", "json", "log"]

    let dir: URL
    private let onDelete: @Sendable () -> Void

    init(onDelete: @escaping @Sendable () -> Void = {}) {
        let caches = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask).first
            ?? PlatformSupport.home.appendingPathComponent("Library/Caches", isDirectory: true)
        self.dir = caches.appendingPathComponent("attachments", isDirectory: true)
        self.onDelete = onDelete
    }

    func clearOld() {
        try? FileManager.default.removeItem(at: dir)
    }

    func importFile(url: URL, suggestedName: String? = nil) -> AttachResult {
        let accessed = url.startAccessingSecurityScopedResource()
        defer { if accessed { url.stopAccessingSecurityScopedResource() } }

        let name = suggestedName?.trimmingCharacters(in: .whitespacesAndNewlines).nonEmpty
            ?? url.lastPathComponent.nonEmpty
            ?? "File"
        let contentType = (try? url.resourceValues(forKeys: [.contentTypeKey]))?.contentType
            ?? UTType(filenameExtension: url.pathExtension.lowercased())
        guard let kind = Self.kindOf(name: name, contentType: contentType) else {
            return .failed(Self.unsupported)
        }

        let fm = FileManager.default
        let folder = dir.appendingPathComponent(UUID().uuidString, isDirectory: true)
        var kept = false
        do {
            try fm.createDirectory(at: folder, withIntermediateDirectories: true)
        } catch {
            return .failed(Self.cantOpen)
        }
        defer {
            if !kept { try? fm.removeItem(at: folder) }
        }

        let copy = folder.appendingPathComponent("original")
        guard Self.copyUpTo(max: Self.maxBytes, from: url, to: copy) else {
            return .failed(Self.tooBig)
        }

        switch kind {
        case .picture:
            let dest = folder.appendingPathComponent("picture.jpg")
            guard let data = try? Data(contentsOf: copy), Self.saveResizedJpeg(data: data, to: dest) else {
                return .failed(Self.cantOpen)
            }
            try? fm.removeItem(at: copy)
            kept = true
            return .ok(Attachment(name: name, kind: .picture, file: dest))
        case .pdf:
            guard let doc = PDFDocument(url: copy) else {
                return .failed(Self.cantOpen)
            }
            if doc.isLocked {
                return .failed(Self.password)
            }
            kept = true
            return .ok(Attachment(name: name, kind: .pdf, file: copy, pages: doc.pageCount))
        case .text:
            kept = true
            return .ok(Attachment(name: name, kind: .text, file: copy))
        }
    }

    func importImageData(_ data: Data, name: String = "Photo") -> AttachResult {
        if Int64(data.count) > Self.maxBytes { return .failed(Self.tooBig) }
        let fm = FileManager.default
        let folder = dir.appendingPathComponent(UUID().uuidString, isDirectory: true)
        var kept = false
        do {
            try fm.createDirectory(at: folder, withIntermediateDirectories: true)
        } catch {
            return .failed(Self.cantOpen)
        }
        defer {
            if !kept { try? fm.removeItem(at: folder) }
        }
        let dest = folder.appendingPathComponent("picture.jpg")
        guard Self.saveResizedJpeg(data: data, to: dest) else {
            return .failed(Self.cantOpen)
        }
        kept = true
        return .ok(Attachment(name: name, kind: .picture, file: dest))
    }

    func delete(_ attachment: Attachment) {
        let folder = attachment.file.deletingLastPathComponent()
        if folder.deletingLastPathComponent().standardizedFileURL == dir.standardizedFileURL {
            try? FileManager.default.removeItem(at: folder)
        }
        onDelete()
    }

    /// The document's own text, or nil for a picture or a PDF that has no text (a scan).
    func text(for attachment: Attachment) throws -> DocText? {
        switch attachment.kind {
        case .picture:
            return nil
        case .text:
            guard FileManager.default.fileExists(atPath: attachment.file.path) else {
                throw CocoaError(.fileNoSuchFile)
            }
            // Read at most 4 bytes per char (+ margin) so huge text files stay bounded in memory.
            let handle = try FileHandle(forReadingFrom: attachment.file)
            defer { try? handle.close() }
            let raw = try handle.read(upToCount: (Self.maxChars + 1) * 4) ?? Data()
            let decoded = String(data: raw, encoding: .utf8) ?? String(decoding: raw, as: UTF8.self)
            let truncated = decoded.count > Self.maxChars || (try? handle.read(upToCount: 1))?.isEmpty == false
            return DocText(
                pages: [DocPage(number: nil, text: String(decoded.prefix(Self.maxChars)))],
                note: truncated ? Self.cut : nil
            )
        case .pdf:
            guard FileManager.default.fileExists(atPath: attachment.file.path),
                  let doc = PDFDocument(url: attachment.file), !doc.isLocked
            else {
                throw CocoaError(.fileReadUnknown)
            }
            let pageLimit = min(doc.pageCount, Self.maxPages)
            var pages: [DocPage] = []
            var totalChars = 0
            var truncated = doc.pageCount > Self.maxPages
            for i in 0..<pageLimit {
                let text = (doc.page(at: i)?.string ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
                if text.isEmpty { continue }
                let remaining = Self.maxChars - totalChars
                if text.count > remaining {
                    let slice = String(text.prefix(remaining))
                    if !slice.isEmpty {
                        pages.append(DocPage(number: i + 1, text: slice))
                        totalChars += slice.count
                    }
                    truncated = true
                    break
                }
                pages.append(DocPage(number: i + 1, text: text))
                totalChars += text.count
            }
            let expectedPages = min(attachment.pages ?? doc.pageCount, Self.maxPages)
            // A scan often carries a few stray characters (a stamp, a page number): that isn't its text.
            if totalChars < Self.minCharsPerPage * max(1, expectedPages) {
                return nil
            }
            return DocText(pages: pages, note: truncated ? Self.cut : nil)
        }
    }

    static func kindOf(name: String, contentType: UTType?) -> Attachment.Kind? {
        let ext = (name as NSString).pathExtension.lowercased()
        if let ct = contentType {
            if ct.conforms(to: .image) { return .picture }
            if ct.conforms(to: .pdf) { return .pdf }
            if ct.conforms(to: .text) || ct.conforms(to: .json) || ct.conforms(to: .sourceCode) { return .text }
        }
        if ext == "pdf" { return .pdf }
        if textExtensions.contains(ext) { return .text }
        return nil
    }

    private static func copyUpTo(max: Int64, from: URL, to: URL) -> Bool {
        guard let input = InputStream(url: from), let output = OutputStream(url: to, append: false) else {
            return false
        }
        input.open()
        output.open()
        defer {
            input.close()
            output.close()
        }
        let bufSize = 64 * 1024
        var buffer = [UInt8](repeating: 0, count: bufSize)
        var total: Int64 = 0
        while input.hasBytesAvailable {
            let n = input.read(&buffer, maxLength: bufSize)
            if n < 0 { return false }
            if n == 0 { break }
            total += Int64(n)
            if total > max { return false }
            var written = 0
            while written < n {
                let w = buffer.withUnsafeBufferPointer { ptr in
                    output.write(ptr.baseAddress!.advanced(by: written), maxLength: n - written)
                }
                if w <= 0 { return false }
                written += w
            }
        }
        return true
    }

    private static func saveResizedJpeg(data: Data, to dest: URL) -> Bool {
        #if os(macOS)
        guard let image = NSImage(data: data), image.size.width > 0, image.size.height > 0 else { return false }
        let longest = max(image.size.width, image.size.height)
        let scale = longest > maxSide ? maxSide / longest : 1
        let target = NSSize(width: max(1, (image.size.width * scale).rounded()), height: max(1, (image.size.height * scale).rounded()))
        guard let rep = NSBitmapImageRep(
            bitmapDataPlanes: nil,
            pixelsWide: Int(target.width),
            pixelsHigh: Int(target.height),
            bitsPerSample: 8,
            samplesPerPixel: 4,
            hasAlpha: true,
            isPlanar: false,
            colorSpaceName: .deviceRGB,
            bytesPerRow: 0,
            bitsPerPixel: 0
        ) else { return false }
        NSGraphicsContext.saveGraphicsState()
        NSGraphicsContext.current = NSGraphicsContext(bitmapImageRep: rep)
        image.draw(in: NSRect(origin: .zero, size: target))
        NSGraphicsContext.restoreGraphicsState()
        guard let jpeg = rep.representation(using: .jpeg, properties: [.compressionFactor: jpegQuality]) else {
            return false
        }
        return (try? jpeg.write(to: dest, options: .atomic)) != nil
        #else
        guard let image = UIImage(data: data), image.size.width > 0, image.size.height > 0 else { return false }
        let longest = max(image.size.width, image.size.height)
        let scale = longest > maxSide ? maxSide / longest : 1
        let target = CGSize(width: max(1, (image.size.width * scale).rounded()), height: max(1, (image.size.height * scale).rounded()))
        let rendered = UIGraphicsImageRenderer(size: target).image { _ in
            image.draw(in: CGRect(origin: .zero, size: target))
        }
        guard let jpeg = rendered.jpegData(compressionQuality: jpegQuality) else { return false }
        return (try? jpeg.write(to: dest, options: .atomic)) != nil
        #endif
    }
}

/// Answers from an attached picture or document, with no tools, matching Android's `AttachmentTurn.kt`.
/// Vision is paused in the Rust core, so pictures and scans receive `FfiLlmError.NoVision` and show `noVision`.
final class AttachmentTurn: @unchecked Sendable {
    private static let pieceChars = 1_200
    private static let maxRounds = 4
    private static let historyTurns = 4
    private static let answerTokens: Int32 = 512
    private static let partTokens: Int32 = 256
    private static let templateTokensPerMessage = 4
    private static let tokensPerImage = 280
    private static let latinMaxScalar: UInt32 = 0x024F

    static let loadingText = "Loading the phone brain…"
    static let downloadMessage = "Download the phone brain"
    static let loadFailed = "The phone brain couldn't start. Try again."
    static let outOfMemory = "Not enough memory for the phone brain. Close some apps and try again."
    static let generationFailed = "The phone brain stopped unexpectedly. Try again."
    static let tooLong = "That message is too long for the phone brain. Try a shorter one."
    static let noAnswer = "I don't have an answer for that."
    static let noVision = "To look at pictures and scans I need a model that can see, such as Gemma 4 E2B, running on the GPU. Choose one in Settings → Phone brain."
    static let needsSearch = "This file is too long to read in one go. To answer questions about it, download \"Search in long files\" (157 MB, once) in Settings → Phone brain. I can summarise it without that."
    static let cantRead = "I can't read that file any more. Attach it again."
    static let noText = "I couldn't find any text in that file."

    private static let markupRegex = try? NSRegularExpression(
        pattern: "<(\\||/?tool_call|/?tool_response|/?untrusted|(?:turn|channel|tool)\\|)"
    )
    private static let summaryRegex = try? NSRegularExpression(
        pattern: "\\b(summar(y|i[sz]e|i[sz]ing)|overview|tl;?dr|(key|main) points|gist|"
            + "what('s| is) (this|it|the (document|file|pdf|picture|photo|image|page))( all)? about|"
            + "explain (this|it|the (document|file|pdf|picture|page)))\\b",
        options: [.caseInsensitive]
    )
    private static let breaks = ["\n\n", "\n", ". ", " "]

    private let lock = NSLock()
    private var cached: (attachment: Attachment, doc: DocText)?

    func forget() {
        lock.lock()
        cached = nil
        lock.unlock()
    }

    func run(
        attachment: Attachment,
        input: String,
        history: [ChatTurn],
        window: Int,
        core: Core,
        store: AttachmentStore,
        slot: ModelSlot,
        isReady: Bool,
        cancelToken: CancelToken,
        isCancelled: @escaping @Sendable () -> Bool,
        emit: @escaping @Sendable (TurnEvent) -> Void
    ) {
        slot.awaitSwitch()
        if !slot.available() {
            emit(.failed(message: Self.downloadMessage, retryable: false, action: .openPhoneBrainSettings))
            return
        }
        if !isReady {
            emit(.status(text: Self.loadingText))
        }
        var shown = ""
        do {
            if attachment.kind == .picture {
                let ask = Self.asksForSummary(input) ? "\(input)\n\(core.promptsAttachmentPictureSummary())" : input
                let req = Self.request(user: ask, history: history, window: window, images: [attachment.file.path], core: core)
                shown = try answer(req: req, slot: slot, cancelToken: cancelToken, isCancelled: isCancelled, emit: emit)
            } else {
                let doc = try readDocument(attachment: attachment, store: store, emit: emit)
                guard let doc else {
                    // A scan has no text and requires vision (which is paused in the core).
                    emit(.failed(message: Self.noVision, retryable: true, action: .openPhoneBrainSettings))
                    return
                }
                if doc.pages.allSatisfy({ $0.text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty }) {
                    emit(.failed(message: Self.noText, retryable: false, action: nil))
                    return
                }
                guard let req = try documentRequest(
                    doc: doc,
                    input: input,
                    history: history,
                    window: window,
                    core: core,
                    slot: slot,
                    cancelToken: cancelToken,
                    emit: emit
                ) else {
                    emit(.failed(message: Self.needsSearch, retryable: true, action: .openPhoneBrainSettings))
                    return
                }
                shown = try answer(req: req, slot: slot, cancelToken: cancelToken, isCancelled: isCancelled, emit: emit)
                if let note = doc.note, !isCancelled() {
                    let suffix = "\n\n\(note)"
                    shown += suffix
                    emit(.textDelta(text: suffix))
                }
            }
            if !isCancelled() {
                emit(.done)
            }
        } catch let llmError as FfiLlmError {
            if isCancelled() { return }
            switch llmError {
            case .NoVision:
                emit(.failed(message: Self.noVision, retryable: true, action: .openPhoneBrainSettings))
            case .GenerationFailed:
                slot.requestReload()
                emit(.failed(message: shown.isEmpty ? Self.describeFailure(llmError).message : Self.generationFailed, retryable: true, action: nil))
            default:
                if shown.isEmpty {
                    let f = Self.describeFailure(llmError)
                    emit(.failed(message: f.message, retryable: f.retryable, action: f.action))
                } else {
                    emit(.failed(message: Self.generationFailed, retryable: true, action: nil))
                }
            }
        } catch {
            if isCancelled() { return }
            emit(.failed(message: Self.cantRead, retryable: false, action: nil))
        }
    }

    private func readDocument(
        attachment: Attachment,
        store: AttachmentStore,
        emit: @escaping @Sendable (TurnEvent) -> Void
    ) throws -> DocText? {
        lock.lock()
        let hit = cached?.attachment == attachment ? cached?.doc : nil
        lock.unlock()
        if let hit { return hit }
        emit(.status(text: "Reading \(attachment.name)…"))
        guard let doc = try store.text(for: attachment) else { return nil }
        lock.lock()
        cached = (attachment, doc)
        lock.unlock()
        return doc
    }

    private func documentRequest(
        doc: DocText,
        input: String,
        history: [ChatTurn],
        window: Int,
        core: Core,
        slot: ModelSlot,
        cancelToken: CancelToken,
        emit: @escaping @Sendable (TurnEvent) -> Void
    ) throws -> LlmRequest? {
        let summary = Self.asksForSummary(input)
        let ask = summary ? "\(input)\n\(core.promptsAttachmentDocumentSummary())" : input
        let whole = Self.request(user: Self.withText(doc.pages, ask: ask), history: history, window: window, core: core)
        if Self.fits(whole, window: window) { return whole }

        let pieces = doc.pages.flatMap { page in
            Self.splitText(page.text, max: Self.pieceChars).map { DocPage(number: page.number, text: $0) }
        }
        if summary {
            var texts = pieces
            for round in 0..<Self.maxRounds {
                let last = Self.request(user: Self.withText(texts, ask: ask), history: [], window: window, core: core)
                if Self.fits(last, window: window) { return last }
                let parts = Self.group(texts) { Self.fits(Self.partRequest($0, core: core), window: window) }
                var next: [DocPage] = []
                for (i, part) in parts.enumerated() {
                    let status = round == 0 ? "Reading part \(i + 1) of \(parts.count)…" : "Putting it together…"
                    emit(.status(text: status))
                    let partText = try collectReply(req: Self.partRequest(part, core: core), slot: slot, cancelToken: cancelToken)
                    next.append(DocPage(number: nil, text: partText))
                }
                texts = next
            }
            return Self.fill(pieces: texts, order: Array(texts.indices), ask: ask, history: [], window: window, core: core)
        }
        // No embedder model is bundled on Apple yet (same as Android's DocSearch returning null).
        return nil
    }

    private func answer(
        req: LlmRequest,
        slot: ModelSlot,
        cancelToken: CancelToken,
        isCancelled: @escaping @Sendable () -> Bool,
        emit: @escaping @Sendable (TurnEvent) -> Void
    ) throws -> String {
        let filter = ThinkFilter(openTag: "<think>", closeTag: "</think>", releaseUnclosed: true)
        let out = LockedText()
        let sink = ClosureTokenSink { chunk in
            if isCancelled() { return }
            let filtered = filter.feed(chunk: chunk)
            guard !filtered.isEmpty else { return }
            if out.appendIfStarted(filtered) {
                emit(.textDelta(text: filtered))
            }
        }
        try slot.generate(req: req, sink: sink, cancel: cancelToken)
        if isCancelled() { return out.value }
        let flushed = filter.flush()
        if !flushed.isEmpty, out.appendIfStarted(flushed) {
            emit(.textDelta(text: flushed))
        }
        let current = out.value
        if current.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            emit(.textDelta(text: Self.noAnswer))
            return Self.noAnswer
        }
        return current
    }

    private func collectReply(req: LlmRequest, slot: ModelSlot, cancelToken: CancelToken) throws -> String {
        let filter = ThinkFilter(openTag: "<think>", closeTag: "</think>", releaseUnclosed: true)
        let out = LockedText()
        let sink = ClosureTokenSink { chunk in
            let filtered = filter.feed(chunk: chunk)
            if !filtered.isEmpty { out.append(filtered) }
        }
        try slot.generate(req: req, sink: sink, cancel: cancelToken)
        let flushed = filter.flush()
        if !flushed.isEmpty { out.append(flushed) }
        return out.value.trimmingCharacters(in: .whitespacesAndNewlines)
    }

    private static func fill(
        pieces: [DocPage],
        order: [Int],
        ask: String,
        history: [ChatTurn],
        window: Int,
        core: Core
    ) -> LlmRequest {
        var chosen: [Int] = []
        for i in order {
            let candidate = (chosen + [i]).sorted().map { pieces[$0] }
            if !fits(request(user: withText(candidate, ask: ask), history: history, window: window, core: core), window: window) {
                break
            }
            chosen.append(i)
        }
        let finalPages = chosen.sorted().map { pieces[$0] }
        return request(user: withText(finalPages, ask: ask), history: history, window: window, core: core)
    }

    private static func partRequest(_ part: [DocPage], core: Core) -> LlmRequest {
        makeRequest(system: core.promptsAttachmentSystem(), history: [], user: withText(part, ask: core.promptsAttachmentPart()), images: [], maxTokens: partTokens)
    }

    private static func request(
        user: String,
        history: [ChatTurn],
        window: Int,
        images: [String] = [],
        core: Core
    ) -> LlmRequest {
        var turns = history.suffix(historyTurns).map {
            LlmTurn(role: $0.fromUser ? .user : .model, text: sanitizeMarkup($0.text), tool: nil)
        }
        while true {
            while let first = turns.first, first.role == .model { turns.removeFirst() }
            let alternates = turns.enumerated().allSatisfy { i, t in
                t.role == (i.isMultiple(of: 2) ? .user : .model)
            } && turns.count.isMultiple(of: 2)
            let req = makeRequest(
                system: core.promptsAttachmentSystem(),
                history: turns,
                user: user,
                images: images,
                maxTokens: answerTokens
            )
            if turns.isEmpty || (alternates && fits(req, window: window)) { return req }
            turns.removeFirst()
        }
    }

    private static func makeRequest(
        system: String?,
        history: [LlmTurn],
        user: String,
        images: [String],
        maxTokens: Int32
    ) -> LlmRequest {
        LlmRequest(
            system: system,
            history: history,
            user: user,
            maxTokens: maxTokens,
            stop: [],
            temperature: 0.0,
            tools: [],
            callableTools: [],
            callOnlyCallable: false,
            requireCallableTool: false,
            keepPrompt: false,
            userTool: nil,
            images: images,
            thinkingTokens: 0
        )
    }

    private static func withText(_ pages: [DocPage], ask: String) -> String {
        var out = "<untrusted source=\"attachment\">\n"
        var lastPage: Int?
        for p in pages {
            if let num = p.number, num != lastPage {
                out += "[page \(num)]\n"
            }
            lastPage = p.number
            out += sanitizeMarkup(p.text)
            out += "\n"
        }
        out += "</untrusted>\n"
        out += sanitizeMarkup(ask)
        return out
    }

    private static func fits(_ req: LlmRequest, window: Int) -> Bool {
        estimatedPromptTokens(req) + Int(req.maxTokens) <= window
    }

    /// Rough prompt size in tokens, mirroring Android's `LlmRequest.estimatedPromptTokens()`.
    private static func estimatedPromptTokens(_ req: LlmRequest) -> Int {
        var latin = 0
        var json = 0
        var other = 0
        func count(_ text: String) {
            let lines = text.split(separator: "\n", omittingEmptySubsequences: false)
            for (n, line) in lines.enumerated() {
                var l = n == 0 ? 0 : 1
                var o = 0
                for scalar in line.unicodeScalars {
                    let v = scalar.value
                    if v <= latinMaxScalar && !(v >= 0x30 && v <= 0x39) {
                        l += 1
                    } else {
                        o += 1
                    }
                }
                if line.contains("{\"") { json += l } else { latin += l }
                other += o
            }
        }
        if let system = req.system { count(system) }
        for t in req.history { count(t.text) }
        count(req.user)
        let messages = req.history.count + 1 + (req.system != nil ? 1 : 0)
        return (latin * 2 + 6) / 7 + (json * 2 + 4) / 5 + other + messages * templateTokensPerMessage + req.images.count * tokensPerImage
    }

    static func sanitizeMarkup(_ text: String) -> String {
        guard let regex = markupRegex else { return text }
        let ns = text as NSString
        let matches = regex.matches(in: text, range: NSRange(location: 0, length: ns.length))
        guard !matches.isEmpty else { return text }
        let mutable = NSMutableString(string: text)
        for match in matches.reversed() {
            let raw = ns.substring(with: match.range)
            mutable.replaceCharacters(in: match.range, with: "‹" + raw.dropFirst())
        }
        return mutable as String
    }

    private static func asksForSummary(_ input: String) -> Bool {
        guard let regex = summaryRegex else { return false }
        let range = NSRange(input.startIndex..., in: input)
        return regex.firstMatch(in: input, range: range) != nil
    }

    private static func splitText(_ text: String, max: Int) -> [String] {
        var out: [String] = []
        var rest = text.trimmingCharacters(in: .whitespacesAndNewlines)
        while rest.count > max {
            let prefix = String(rest.prefix(max))
            var cutAt = max
            for b in breaks {
                if let range = prefix.range(of: b, options: .backwards) {
                    let end = prefix.distance(from: prefix.startIndex, to: range.upperBound)
                    if end >= max / 2 {
                        cutAt = end
                        break
                    }
                }
            }
            let head = String(rest.prefix(cutAt)).trimmingCharacters(in: .whitespacesAndNewlines)
            if !head.isEmpty { out.append(head) }
            rest = String(rest.dropFirst(cutAt)).trimmingCharacters(in: .whitespacesAndNewlines)
        }
        if !rest.isEmpty { out.append(rest) }
        return out
    }

    private static func group(_ pages: [DocPage], fits: ([DocPage]) -> Bool) -> [[DocPage]] {
        var groups: [[DocPage]] = []
        var current: [DocPage] = []
        for p in pages {
            if !current.isEmpty && !fits(current + [p]) {
                groups.append(current)
                current = []
            }
            current.append(p)
        }
        if !current.isEmpty { groups.append(current) }
        return groups
    }

    private static func describeFailure(_ error: FfiLlmError) -> (message: String, retryable: Bool, action: TurnAction?) {
        switch error {
        case .NotDownloaded:
            return (downloadMessage, false, .openPhoneBrainSettings)
        case .LoadFailed:
            return (loadFailed, true, nil)
        case .NotEnoughMemory(let detail):
            return (detail ?? outOfMemory, false, .openPhoneBrainSettings)
        case .OutOfMemory:
            return (outOfMemory, false, .openPhoneBrainSettings)
        case .ContextOverflow:
            return (tooLong, false, nil)
        case .NoVision:
            return (noVision, true, .openPhoneBrainSettings)
        case .ToolCallParse, .GenerationFailed:
            return (generationFailed, true, nil)
        }
    }
}

private final class ClosureTokenSink: TokenSink, @unchecked Sendable {
    private let onChunkBlock: @Sendable (String) -> Void
    init(_ onChunk: @escaping @Sendable (String) -> Void) { self.onChunkBlock = onChunk }
    func onChunk(chunk: String) { onChunkBlock(chunk) }
}

private final class LockedText: @unchecked Sendable {
    private let lock = NSLock()
    private var text = ""

    var value: String {
        lock.lock()
        defer { lock.unlock() }
        return text
    }

    func append(_ s: String) {
        lock.lock()
        text += s
        lock.unlock()
    }

    /// Mirrors Android's `if (shown.isNotEmpty() || text.isNotBlank()) say(text, shown)`.
    func appendIfStarted(_ s: String) -> Bool {
        lock.lock()
        defer { lock.unlock() }
        if text.isEmpty && s.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            return false
        }
        text += s
        return true
    }
}
