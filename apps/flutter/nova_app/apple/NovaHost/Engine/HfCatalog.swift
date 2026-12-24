import Foundation

/// The Hugging Face model search (`hf.*`, `hf.state`), on the Rust `source-hf` client through `NetClient`.
/// The Apple counterpart of Android's `HfCatalogRepository`.
@MainActor
final class HfCatalog {
    struct Entry {
        var base: FfiHfCatalogEntry
        var fileName: String
        var downloadUrl: String
        var sizeBytes: Int64?
        var sha256: String?
    }

    struct Query {
        var text = ""
        var sort = "Trending"
        var author: String?
        var maxParameters: Int64?
        var recommendedOnly = false
    }

    private let net: NetClient
    private(set) var entries: [Entry] = []
    private var cache: [String: Entry] = [:]
    private var loading = false
    private var loadingMore = false
    private var error: String?
    private var query = Query()
    private var nextCursor: String?
    private var generation = 0
    private var fileInfoInFlight: Set<String> = []
    private var fileInfoFailed: Set<String> = []

    let state = HostSubject<[String: Any]>([:])
    let tokenIsSet: HostSubject<Bool>

    init(net: NetClient) {
        self.net = net
        self.tokenIsSet = HostSubject(Keychain.get(Keychain.hfTokenKey) != nil)
        publish()
    }

    private var token: String? { Keychain.get(Keychain.hfTokenKey) }

    func setToken(_ value: String?) {
        Keychain.set(value, for: Keychain.hfTokenKey)
        tokenIsSet.send(token != nil)
    }

    func ensureLoaded() {
        if entries.isEmpty && !loading { run(reset: true) }
    }

    func refresh() { run(reset: true) }

    func search(_ q: Query) {
        query = q
        run(reset: true)
    }

    func loadMore() {
        guard nextCursor != nil, !loading, !loadingMore else { return }
        run(reset: false)
    }

    private func ffiQuery() -> FfiHfSearchQuery {
        let sort: FfiHfSort
        switch query.sort {
        case "Downloads": sort = .downloads
        case "Likes": sort = .likes
        case "Updated": sort = .updated
        default: sort = .trending
        }
        var maxParams = query.maxParameters.map { UInt64(max(0, $0)) }
        if query.recommendedOnly {
            let cap = UInt64(max(0, maxRecommendedParametersForRam(totalRamBytes: MacMemory.totalBytes())))
            maxParams = min(maxParams ?? cap, cap)
        }
        return FfiHfSearchQuery(
            text: query.text,
            sort: sort,
            author: query.author?.nonEmpty,
            pipelineTag: nil,
            tags: [],
            maxParameters: maxParams
        )
    }

    private func run(reset: Bool) {
        generation += 1
        let gen = generation
        let cursor = reset ? nil : nextCursor
        if reset {
            loading = true
        } else {
            loadingMore = true
        }
        error = nil
        publish()
        let q = ffiQuery()
        let netRef = net
        let tok = token
        Task.detached(priority: .userInitiated) {
            let result = Result { try netRef.hfSearch(query: q, cursor: cursor, hfToken: tok) }
            await MainActor.run { [weak self] in
                guard let self, gen == self.generation else { return }
                self.loading = false
                self.loadingMore = false
                switch result {
                case .success(let page):
                    let fresh = page.entries.map { e -> Entry in
                        self.cache[e.id] ?? Entry(base: e, fileName: e.fileName, downloadUrl: e.downloadUrl)
                    }
                    for e in fresh { self.cache[e.base.id] = e }
                    self.entries = reset ? fresh : self.entries + fresh
                    self.nextCursor = page.nextCursor
                case .failure(let err):
                    self.error = (err as? FfiCatalogError).map { if case .Failed(let d) = $0 { return d } else { return "\($0)" } }
                        ?? "\(err)"
                    if reset { self.entries = [] }
                }
                self.publish()
            }
        }
    }

    func chooseFile(id: String, fileName: String) {
        guard var entry = cache[id] else { return }
        entry.fileName = fileName
        entry.downloadUrl = net.hfDownloadUrl(repoId: id, sha: entry.base.sha, fileName: fileName)
        entry.sizeBytes = nil
        entry.sha256 = nil
        update(entry)
    }

    func cachedEntry(_ id: String) -> Entry? { cache[id] }

    /// The repo `repoId` from a search for its name (a pasted link or id).
    func lookupRepo(_ repoId: String) async -> [String: Any]? {
        let parts = repoId.split(separator: "/")
        let q = FfiHfSearchQuery(
            text: parts.last.map(String.init) ?? repoId,
            sort: .downloads,
            author: parts.count > 1 ? String(parts[0]) : nil,
            pipelineTag: nil,
            tags: [],
            maxParameters: nil
        )
        let netRef = net
        let tok = token
        let page = await Task.detached { try? netRef.hfSearch(query: q, cursor: nil, hfToken: tok) }.value
        guard let found = page?.entries.first(where: { $0.id.lowercased() == repoId.lowercased() }) else { return nil }
        let entry = cache[found.id] ?? Entry(base: found, fileName: found.fileName, downloadUrl: found.downloadUrl)
        cache[found.id] = entry
        return encode(entry)
    }

    /// Size and hash of the entry's chosen file.
    func fetchFileInfo(_ id: String) async -> [String: Any]? {
        guard let entry = cache[id] else { return nil }
        let netRef = net
        let tok = token
        let info = await Task.detached {
            try? netRef.fetchHfFileInfo(repoId: entry.base.id, sha: entry.base.sha, fileName: entry.fileName, hfToken: tok)
        }.value
        guard var current = cache[id], current.fileName == entry.fileName else { return cache[id].map(encode) }
        if let info {
            current.sizeBytes = info.sizeBytes.map { Int64(clamping: $0) }
            current.sha256 = info.sha256
            update(current)
        }
        return encode(current)
    }

    /// Looks up sizes for the rows on screen: at most 3 at once, and a file that failed isn't asked again.
    func prefetch(_ ids: [String]) {
        for id in ids {
            guard let entry = cache[id], entry.sizeBytes == nil else { continue }
            let key = "\(id):\(entry.fileName)"
            guard !fileInfoInFlight.contains(key), !fileInfoFailed.contains(key), fileInfoInFlight.count < 3 else { continue }
            fileInfoInFlight.insert(key)
            Task { @MainActor in
                let result = await self.fetchFileInfo(id)
                self.fileInfoInFlight.remove(key)
                if result?["sizeBytes"] is NSNull || result == nil { self.fileInfoFailed.insert(key) }
            }
        }
    }

    private func update(_ entry: Entry) {
        cache[entry.base.id] = entry
        if let idx = entries.firstIndex(where: { $0.base.id == entry.base.id }) { entries[idx] = entry }
        publish()
    }

    private func publish() {
        state.send([
            "entries": entries.map(encode),
            "loading": loading,
            "loadingMore": loadingMore,
            "error": error as Any? ?? NSNull(),
            "query": [
                "text": query.text,
                "sort": query.sort,
                "author": query.author as Any? ?? NSNull(),
                "maxParameters": query.maxParameters as Any? ?? NSNull(),
                "recommendedOnly": query.recommendedOnly,
            ],
            "nextCursor": nextCursor as Any? ?? NSNull(),
        ])
    }

    func encode(_ e: Entry) -> [String: Any] {
        let b = e.base
        let f = b.features
        let recommended = recommendedFile(
            totalRamBytes: MacMemory.totalBytes(),
            deltaNetCpuOnly: false,
            architecture: b.architecture.nonEmpty,
            parameterCount: b.parameterCount.map { Int64(clamping: $0) },
            fileNames: b.files
        )
        return [
            "id": b.id,
            "name": b.name,
            "sha": b.sha,
            "fileName": e.fileName,
            "downloadUrl": e.downloadUrl,
            "downloads": Int64(clamping: b.downloads),
            "likes": Int64(clamping: b.likes),
            "lastModified": b.lastModified,
            "tags": b.tags,
            "vision": f.vision,
            "audioInput": f.audioInput,
            "reasoning": f.reasoning,
            "tools": f.tools,
            "longContext": f.longContext,
            "moe": f.moe,
            "quantization": net.hfQuantLabel(fileName: e.fileName) ?? f.quantization as Any? ?? NSNull(),
            "contextWindow": f.contextWindow.map { Int64($0) as Any } ?? NSNull(),
            "languages": f.languages,
            "needsSignIn": f.needsSignIn,
            "sizeBytes": e.sizeBytes as Any? ?? NSNull(),
            "sha256": e.sha256 as Any? ?? NSNull(),
            "tested": b.tested,
            "files": b.files,
            "defaultFileName": b.fileName,
            "fileSizes": [String: Any](),
            "architecture": b.architecture,
            "parameterCount": b.parameterCount.map { Int64(clamping: $0) as Any } ?? NSNull(),
            "recommendedFileName": recommended as Any? ?? NSNull(),
        ]
    }
}
