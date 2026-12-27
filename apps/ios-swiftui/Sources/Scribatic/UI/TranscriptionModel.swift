import AVFoundation
import BackgroundAssets
import Foundation
import Observation
import UIKit

/// `@MainActor` view model. It never performs work itself — it awaits the
/// `ScribaticEngine` actor and publishes immutable snapshots, so the main actor
/// only ever does diffing and layout.
@MainActor
@Observable
final class TranscriptionModel {

    /// What the recorder is doing, as the UI needs to understand it.
    ///
    /// A single status string conflated two different things — a state to read
    /// calmly and a failure needing action — which left the view unable to tell
    /// them apart, so both rendered as the same grey caption.
    enum Phase: Equatable {
        case starting
        case ready
        case recording
        case paused
        /// After stop: finishing the transcript, saving, identifying speakers.
        case processing(String)
        case failed(String)

        var label: String {
            switch self {
            case .starting:              return "Preparing"
            case .ready:                 return "Ready"
            case .recording:             return "Recording"
            case .paused:                return "Paused"
            case let .processing(step):  return step
            case .failed:                return "Stopped"
            }
        }

        var isFailure: Bool {
            if case .failed = self { return true }
            return false
        }
    }

    /// Screens pushed over the notes list.
    enum Route: Hashable {
        case recorder
        case note(Int64)
        /// An add-on's screen: its index in `Extensions.screens`.
        case extensionScreen(Int)
    }

    /// A moment in a note to scroll to and mark once, e.g. from a search result.
    struct NoteFocus: Equatable {
        let noteID: Int64
        let atMs: Int64
    }

    // MARK: - Published state

    private(set) var phase: Phase = .starting
    /// The live transcript of the recording in progress.
    private(set) var segments: [TranscriptSegmentValue] = []
    /// "auto" or the ISO 639-1 code recordings are pinned to.
    private(set) var spokenLanguage = UserDefaults.standard.string(forKey: "language") ?? autoLanguage
    /// The recording's language once known; empty while it is being detected.
    private(set) var sessionLanguage = ""
    private(set) var notes: [NoteSummaryValue] = []
    private(set) var canIdentifySpeakers = false
    /// Which note's recording is playing, if any.
    private(set) var playingNoteID: Int64?
    /// The start of the card being played; nil for the whole recording.
    private(set) var playingSpan: Int64?
    /// Where a note's recording is, or was when it was stopped: the slider
    /// under the player. Play goes on from here.
    private(set) var playheadMs: Int64 = 0
    private(set) var playheadNoteID: Int64?
    @ObservationIgnored private var spanTask: Task<Void, Never>?
    /// A note-level operation in flight ("Identifying speakers…").
    private(set) var busyNoteID: Int64?
    /// The accurate model is on the device: notes are finished after Stop.
    private(set) var canRefine = false
    /// Languages with a model of their own on this device: "beta" in the lists.
    private(set) var betaLanguages: Set<String> = []
    /// The note being finished after Stop, what is happening and how far (-1: unknown).
    private(set) var finishingNoteID: Int64?
    private(set) var finishingStep = ""
    private(set) var finishingProgress: Float = -1
    @ObservationIgnored private var finishChain: Task<Void, Never>?
    /// Bumped whenever a note changes, so an open note screen reloads.
    private(set) var noteRevision = 0
    /// Transient failure from a note operation, for an alert.
    var noteError: String?

    var path: [Route] = []
    /// Set by `openNote(_:atMs:)`; the note screen clears it once shown.
    var focus: NoteFocus?

    /// One row of the model setup screen.
    struct ModelRow: Identifiable, Equatable {
        var id: String { spec.id }
        let spec: ModelSpecValue
        let installed: Bool
        let wanted: Bool
        /// With any later parts of a split model.
        var files: [String] = []
        var bytes: Int64 = 0
    }

    private(set) var models: [ModelRow] = []
    /// First run, or a wanted model went missing: setup replaces everything.
    private(set) var modelsNeeded = false
    /// Setup opened later from the notes list, as a sheet.
    var showingModels = false
    /// "Downloading models — 40%" while Apple-hosted packs download.
    private(set) var packStatus: String?
    /// How far the pack download has got, 0 to 1; nil before Apple's first
    /// report of it, and when nothing is downloading.
    private(set) var packFraction: Double?
    /// "445 MB": the size of the pack being downloaded.
    private(set) var packSize: String?
    /// The download has not moved for a minute: the setup screen says so and
    /// offers to start it again, instead of a spinner that never ends.
    private(set) var packStalled = false
    /// Packs could not be fetched from Apple: the setup screen offers to try again.
    private(set) var packsUnavailable = false
    /// When the download last moved, for `packStalled`.
    @ObservationIgnored private var packMovedAt = Date()
    /// Try again was pressed on a stalled download, or another pack was asked
    /// for meanwhile: once this pass has ended, the packs are asked for again.
    @ObservationIgnored private var packRestart = false
    /// The packs the pass under way is fetching.
    @ObservationIgnored private var packPass: Set<String> = []
    /// How long a download may stand still before the screen says so.
    private static let packStallAfter: TimeInterval = 60
    /// The pack download under way, so switching its model off can stop it.
    @ObservationIgnored private var packDownload: (id: String, task: Task<Void, Error>)?

    /// The required models are present, so the engine can start. An optional
    /// model that is still on its way does not hold the app back: it finishes
    /// in the background and is picked up the next time the engine starts.
    var modelsReady: Bool {
        !models.isEmpty && models.filter(\.spec.required).allSatisfy(\.installed)
    }

    private let installer = ModelInstaller()

    var failureMessage: String? {
        if case let .failed(message) = phase { return message }
        return nil
    }

    private var engine: ScribaticEngine?
    private var configuration: ScribaticEngine.Configuration?
    private var streamTask: Task<Void, Never>?
    private let capture = AudioCapture()
    private var recordingStartedAt = Date()
    /// Paused by an interruption rather than by the user, so it may resume
    /// by itself when the interruption ends.
    @ObservationIgnored private var pausedByInterruption = false
    /// Watches free storage while recording.
    @ObservationIgnored private var storageTask: Task<Void, Never>?
    @ObservationIgnored private var memoryObserver: NSObjectProtocol?
    /// When iOS last warned that memory is low.
    private(set) var lowMemoryAt: Date?
    /// Why recording might not go well, for the user to confirm first.
    var recordingCaution: String?
    /// "Importing — 40%" while audio from elsewhere is converted.
    private(set) var importingAudio: String?
    /// "Backing up — 40%" or "Restoring — 40%" while either runs.
    private(set) var backupProgress: String?
    var lastBackup: Date? {
        get { UserDefaults.standard.object(forKey: "lastBackup") as? Date }
        set { UserDefaults.standard.set(newValue, forKey: "lastBackup") }
    }
    var canBackUp: Bool { engine != nil }
    private var player: AVAudioPlayer?
    private var playerDelegate: PlayerDelegate?

    // MARK: - Lifecycle

    /// Warms the engine only. The microphone is deliberately NOT opened here:
    /// for an app whose whole claim is that audio never leaves the device, a
    /// mic that goes live the instant the app launches is the wrong default.
    /// Capture begins when the user presses record, and not before.
    func prepare() async {
        guard engine == nil else { return }
        phase = .starting
        if memoryObserver == nil {
            memoryObserver = NotificationCenter.default.addObserver(
                forName: UIApplication.didReceiveMemoryWarningNotification, object: nil, queue: .main
            ) { [weak self] _ in
                MainActor.assumeIsolated { self?.lowMemoryAt = Date() }
            }
        }

        installer.sweepPartials()
        refreshModels()
        guard installer.isReady() else {
            modelsNeeded = true
            Task { await fetchWantedPacks() }
            return
        }

        do {
            let configuration = try ScribaticEngine.Configuration.resolved(installer)
            let engine = try ScribaticEngine(configuration: configuration)
            self.configuration = configuration
            self.engine = engine
            try await engine.warmUp()
            canIdentifySpeakers = engine.canIdentifySpeakers
            canRefine = engine.canRefine
            betaLanguages = Set(spokenLanguages.filter { engine.hasLanguageModel($0) })
            await refreshNotes()
            phase = .ready
            Task { await settleAllRecordings() }
            // A model asked for in an earlier session (the 2.5 GB summaries
            // one, closed mid-download) is fetched again, not left "downloading".
            Task { await fetchWantedPacks() }
        } catch {
            // Say which model and why, not only the engine's status: this is
            // what a tester copies into a report.
            phase = .failed("\(error)\n\n\(installer.diagnosis())")
            // Otherwise the `engine == nil` guard makes "Try again" a no-op.
            self.engine = nil
        }
    }

    // MARK: - Models

    /// Optional models are offered only when an installed add-on uses them
    /// (`Extensions.optionalModels`): otherwise the summaries model would be
    /// a 2.5 GB download that does nothing.
    func refreshModels() {
        Extensions.install()
        models = installer.catalog
            .filter { ($0.required || Extensions.optionalModels.contains($0.fileName)) && $0.partOf.isEmpty }
            .map { spec in
                let all = [spec] + installer.partsOf(spec)
                return ModelRow(spec: spec, installed: installer.isInstalled(spec), wanted: installer.isWanted(spec),
                                files: all.map(\.fileName), bytes: all.map(\.sizeBytes).reduce(0, +))
            }
    }

    /// Leaving out an optional model also deletes it if installed: the only
    /// reason to decline the instruct model is its 2.5 GB.
    func setModelWanted(_ spec: ModelSpecValue, _ wanted: Bool) {
        installer.setWanted(spec, wanted)
        refreshModels()
        let pack = ModelInstaller.packID(for: spec)
        Task {
            if wanted {
                await fetchWantedPacks()
            } else {
                // Removing alone leaves a download that is under way running.
                if let download = packDownload, download.id == pack { download.task.cancel() }
                await installer.removePack(pack)
                refreshModels()
            }
        }
    }

    /// Fetches every wanted pack not yet on the device from Apple, reporting
    /// progress. If this install cannot get packs at all, flags it so the
    /// setup screen offers to try again; the models come only from Apple.
    func fetchWantedPacks() async {
        let missing = Set(models.filter { $0.wanted && !$0.installed }.map { ModelInstaller.packID(for: $0.spec) })
        guard !missing.isEmpty else { return }
        guard packStatus == nil else {
            // A pack asked for while others download (Pro's model, bought
            // during the first download) is fetched once they are done,
            // not left until the next launch.
            if !missing.isSubset(of: packPass) { packRestart = true }
            return
        }
        packPass = missing
        defer { packPass = [] }

        // Required pack first: the app can start as soon as it lands, and the
        // 2.5 GB optional one must not keep it waiting.
        for id in missing.sorted(by: { a, _ in a == "models-core" }) {
            // Never cancelled: it ends itself on the pack's last update. On
            // cancellation the system's sequence throws CancellationError
            // though its Failure is Never, and the standard library's
            // next(isolation:) aborts the app casting it (seen on iOS 26.3,
            // on the first install, the only time packs download).
            Task { [weak self] in
                for await update in AssetPackManager.shared.statusUpdates(forAssetPackWithID: id) {
                    switch update {
                    case let .downloading(_, progress):
                        let fraction = progress.fractionCompleted
                        await MainActor.run {
                            // A late update must not bring back a finished download.
                            guard let self, self.packDownload?.id == id else { return }
                            if fraction != self.packFraction {
                                self.packMovedAt = Date()
                                self.packStalled = false
                            }
                            self.packFraction = fraction
                            self.packStatus = "Downloading models — \(Int(fraction * 100))%"
                        }
                    case .finished, .failed:
                        return
                    default:
                        break
                    }
                }
            }
            packStatus = "Downloading models"
            packFraction = nil
            packSize = ByteCountFormatter.string(
                fromByteCount: installer.catalog.filter { ModelInstaller.packID(for: $0) == id }.map(\.sizeBytes).reduce(0, +),
                countStyle: .file)
            packMovedAt = Date()
            packStalled = false
            let installer = self.installer
            let download = Task { try await installer.fetchPack(id) }
            packDownload = (id, download)
            // Apple reports nothing when a download stands still, so the
            // clock is watched here. Ends with the download.
            let watch = Task { [weak self] in
                while !Task.isCancelled {
                    try? await Task.sleep(for: .seconds(5))
                    guard let self, !Task.isCancelled, self.packDownload?.id == id else { return }
                    if Date().timeIntervalSince(self.packMovedAt) > Self.packStallAfter { self.packStalled = true }
                }
            }
            defer { watch.cancel() }
            do {
                try await download.value
            } catch {
                // A cancel is the user leaving the model out, not a sign that
                // this install can't get packs.
                if !download.isCancelled {
                    packsUnavailable = true
                    // An optional model is no longer waited for: its feature
                    // offers the download again, and asking again retries.
                    if id != "models-core" {
                        for model in models where !model.spec.required && ModelInstaller.packID(for: model.spec) == id {
                            installer.setWanted(model.spec, false)
                        }
                        noteError = "The summaries model couldn't be downloaded. Check the connection and try again."
                    }
                }
            }
            packDownload = nil
            watch.cancel()
            packStalled = false
            packFraction = nil
            refreshModels()
            // First run, blocked only on the required pack: carry on the
            // moment it lands, without waiting for the optional one.
            if engine == nil, modelsNeeded, modelsReady { await continueFromModels() }
        }
        packStatus = nil
        packSize = nil
        refreshModels()
        // First run, blocked only on the download: carry on.
        if engine == nil, modelsNeeded, modelsReady { await continueFromModels() }
        if packRestart {
            packRestart = false
            packPass = []
            await fetchWantedPacks()
        }
    }

    /// After Apple could not deliver the models, or the download stood still:
    /// ask again. A download still under way is stopped first and asked for
    /// again once it has; what the system already has of it is its to keep.
    func retryPacks() {
        packsUnavailable = false
        packStalled = false
        packMovedAt = Date()
        if let download = packDownload {
            packRestart = true
            download.task.cancel()
        } else {
            Task { await fetchWantedPacks() }
        }
    }

    /// From the setup screen: start the engine, or just close if it runs.
    func continueFromModels() async {
        guard modelsReady else { return }
        modelsNeeded = false
        showingModels = false
        await prepare()
    }

    func refreshNotes() async {
        guard let engine else { return }
        notes = await engine.listNotes()
    }

    func setSpokenLanguage(_ code: String) {
        UserDefaults.standard.set(code, forKey: "language")
        spokenLanguage = code
    }

    // MARK: - Storage and memory

    /// iOS warned of low memory in the last five minutes.
    var lowMemory: Bool { lowMemoryAt.map { Date().timeIntervalSince($0) < 300 } ?? false }

    func deviceStatus() -> DeviceStatus { DeviceStatus.current(configuration) }

    /// The record button: straight to the recorder, unless storage or memory
    /// say it may not go well, in which case `recordingCaution` asks first.
    /// With almost no space left, recording does not start at all.
    func requestRecording() {
        let free = DeviceStatus.freeBytes()
        guard free >= DeviceStatus.minimumFree else {
            noteError = "There isn't enough free storage to record. Free up space on this device, or delete recordings you no longer need."
            return
        }
        var cautions: [String] = []
        if free < DeviceStatus.warningLevel {
            let size = ByteCountFormatter.string(fromByteCount: free, countStyle: .file)
            let left = Double(free - DeviceStatus.minimumFree) / Double(DeviceStatus.bytesPerSecond)
            cautions.append("Only \(size) free: \(durationEstimate(left).lowercased()) of recording. It stops and is saved if space runs out.")
        }
        if lowMemory {
            cautions.append("Memory is low, so iOS may close the app during a long recording. What was recorded is kept.")
        }
        if cautions.isEmpty {
            path.append(.recorder)
        } else {
            recordingCaution = cautions.joined(separator: "\n\n")
        }
    }

    func confirmRecording() {
        recordingCaution = nil
        path.append(.recorder)
    }

    /// Checks free space every 30 s while recording, and stops and saves
    /// before the file can no longer be written.
    private func watchStorage() {
        storageTask?.cancel()
        storageTask = Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(for: .seconds(30))
                guard let self, self.phase == .recording || self.phase == .paused else { return }
                if DeviceStatus.freeBytes() < DeviceStatus.minimumFree {
                    self.stopAfterFailure("Storage is almost full, so recording stopped.")
                    return
                }
            }
        }
    }

    // MARK: - Backup

    /// Writes an encrypted backup into `folder`, which the user chose. Returns
    /// what to tell them.
    func backUp(to folder: URL, passphrase: String, includeRecordings: Bool) async -> String {
        guard let engine, let configuration else { return "The app isn't ready yet." }
        let access = folder.startAccessingSecurityScopedResource()
        defer { if access { folder.stopAccessingSecurityScopedResource() } }
        let work = FileManager.default.temporaryDirectory.appending(path: "backup-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: work) }
        backupProgress = "Backing up"
        defer { backupProgress = nil }
        do {
            try FileManager.default.createDirectory(at: work, withIntermediateDirectories: true)
            let database = work.appending(path: "notes.sqlite")
            try await engine.writeBackup(database.path(percentEncoded: false))
            let recordings = includeRecordings
                ? ((try? FileManager.default.contentsOfDirectory(at: URL(filePath: configuration.recordingsDirectory),
                                                                 includingPropertiesForKeys: nil)) ?? [])
                    .filter { $0.lastPathComponent.hasPrefix("recording-") && ["wav", "m4a"].contains($0.pathExtension) }
                : []
            let needed = ([database] + recordings).map(Backup.fileSize).reduce(0, +)
            guard DeviceStatus.freeBytes() >= needed + DeviceStatus.minimumFree else {
                throw Backup.BackupError.notEnoughSpace(needed: needed)
            }
            let stamp = Date().formatted(.iso8601.year().month().day())
            var destination = folder.appending(path: "Scribatic backup \(stamp).\(Backup.fileExtension)")
            var copy = 2
            while FileManager.default.fileExists(atPath: destination.path(percentEncoded: false)) {
                destination = folder.appending(path: "Scribatic backup \(stamp) \(copy).\(Backup.fileExtension)")
                copy += 1
            }
            let target = destination
            try await Task.detached {
                var shown = -1
                try Backup.write(database: database, recordings: recordings, to: target, passphrase: passphrase) { progress in
                    let percent = Int(progress * 100)
                    guard percent != shown else { return }
                    shown = percent
                    Task { @MainActor in self.backupProgress = "Backing up — \(percent)%" }
                }
            }.value
            lastBackup = Date()
            let notes = self.notes.count
            let what = switch (notes == 1, includeRecordings) {
            case (true, true): "1 note and its recording"
            case (true, false): "1 note"
            case (false, true): "\(notes) notes and their recordings"
            case (false, false): "\(notes) notes"
            }
            return "\(what) backed up to \(destination.lastPathComponent)."
        } catch {
            return "The backup could not be made. \(error.localizedDescription)"
        }
    }

    /// Restores the notes in `file` that aren't already here. Returns what to
    /// tell the user.
    func restore(from file: URL, passphrase: String) async -> String {
        guard let engine else { return "The app isn't ready yet." }
        let access = file.startAccessingSecurityScopedResource()
        defer { if access { file.stopAccessingSecurityScopedResource() } }
        let work = FileManager.default.temporaryDirectory.appending(path: "restore-\(UUID().uuidString)")
        defer { try? FileManager.default.removeItem(at: work) }
        backupProgress = "Restoring"
        defer { backupProgress = nil }
        do {
            let needed = Backup.fileSize(file)
            guard DeviceStatus.freeBytes() >= needed + DeviceStatus.minimumFree else {
                throw Backup.BackupError.notEnoughSpace(needed: needed)
            }
            try await Task.detached {
                var shown = -1
                try Backup.unpack(file, passphrase: passphrase, into: work) { progress in
                    let percent = Int(progress * 100)
                    guard percent != shown else { return }
                    shown = percent
                    Task { @MainActor in self.backupProgress = "Restoring — \(percent)%" }
                }
            }.value
            let result = try await engine.restoreBackup(database: work.appending(path: "notes.sqlite").path(percentEncoded: false),
                                                        recordings: work.appending(path: "recordings").path(percentEncoded: false))
            await noteChanged()
            if result.restored == 0 {
                return result.skipped == 1 ? "Nothing new to restore: that note is already here."
                                           : "Nothing new to restore: all \(result.skipped) notes are already here."
            }
            let restored = result.restored == 1 ? "1 note restored" : "\(result.restored) notes restored"
            let skipped = result.skipped == 0 ? "" : result.skipped == 1 ? "; 1 was already here" : "; \(result.skipped) were already here"
            return restored + skipped + "."
        } catch {
            return "The backup could not be restored. \(error.localizedDescription)"
        }
    }

    // MARK: - Importing audio

    /// Audio recorded elsewhere becomes a note like any recording: converted
    /// on this device, then transcribed and its speakers identified.
    func importAudio(_ url: URL) async {
        guard let engine, let configuration else { return }
        let access = url.startAccessingSecurityScopedResource()
        defer { if access { url.stopAccessingSecurityScopedResource() } }
        importingAudio = "Importing"
        defer { importingAudio = nil }
        stopPlayback()

        let destination = AudioCapture.newRecordingURL(in: URL(filePath: configuration.recordingsDirectory))
        do {
            try await Task.detached {
                var shown = -1
                try AudioImport.convert(url, to: destination) { progress in
                    let percent = Int(progress * 100)
                    guard percent != shown else { return }
                    shown = percent
                    Task { @MainActor in self.importingAudio = "Importing — \(percent)%" }
                }
            }.value
        } catch {
            noteError = "The audio could not be imported. \(error.localizedDescription)"
            return
        }
        let title = url.deletingPathExtension().lastPathComponent
        guard let id = await engine.importRecording(destination.path(percentEncoded: false), title: title,
                                                    createdAt: Date()) else {
            try? FileManager.default.removeItem(at: destination)
            noteError = "The audio could not be imported."
            return
        }
        await refreshNotes()
        path = [.note(id)]
        finishNote(id)
    }

    // MARK: - Recording

    func startRecording() async {
        guard let engine, let configuration else { return }
        stopPlayback()

        do {
            try await AudioCapture.requestPermission()
            // Backgrounding while idle hibernated it; a no-op when warm.
            try await engine.warmUp()
            await engine.setLanguage(spokenLanguage)
            await engine.beginSession()
            segments = []
            sessionLanguage = ""
            recordingStartedAt = Date()
            let url = AudioCapture.newRecordingURL(in: URL(filePath: configuration.recordingsDirectory))
            capture.onEvent = { [weak self] event in self?.captureEvent(event) }
            pausedByInterruption = false
            try capture.start(writingTo: url) { buffer, frameCount in
                // Render thread. nonisolated by design — the lock-free ring
                // buffer on the C++ side is what makes this safe.
                engine.pushAudio(buffer, frameCount: frameCount)
            }
            phase = .recording
            startStreaming()
            watchStorage()
        } catch {
            phase = .failed(error.localizedDescription)
        }
    }

    func pauseRecording() {
        guard phase == .recording else { return }
        capture.pause()
        phase = .paused
    }

    func resumeRecording() {
        guard phase == .paused else { return }
        pausedByInterruption = false
        do {
            try capture.resume()
            phase = .recording
        } catch {
            stopAfterFailure("Recording could not resume: \(error.localizedDescription)")
        }
    }

    /// Mid-recording, a failure must not leave the microphone open behind an
    /// error screen with no way to stop it: stop, save what was recorded (the
    /// accurate pass then transcribes all of it), and say why.
    private func stopAfterFailure(_ message: String) {
        if phase == .recording || phase == .paused {
            stopRecording()
            noteError = "\(message)\n\nEverything recorded up to then has been saved."
        } else {
            phase = .failed(message)
        }
    }

    /// A call, Siri or an alarm pauses the recording, as the Pause button
    /// would; iOS says when it may carry on, and otherwise Resume does. A
    /// failure stops and saves, so the note keeps everything up to it.
    private func captureEvent(_ event: AudioCapture.Event) {
        switch event {
        case .interruptionBegan:
            guard phase == .recording else { return }
            pauseRecording()
            pausedByInterruption = true
        case let .interruptionEnded(shouldResume):
            guard phase == .paused, pausedByInterruption else { return }
            if shouldResume {
                resumeRecording()
            }
        case let .failed(message):
            guard phase == .recording || phase == .paused else { return }
            stopAfterFailure(message)
        }
    }

    /// Stops capture, then turns the recording into a saved note: decode the
    /// tail, persist, identify speakers, and open the note.
    ///
    /// Speakers are identified here, straight away, because it needs the
    /// audio — and deleting the audio is the very next thing a user may do.
    func stopRecording() {
        guard phase == .recording || phase == .paused else { return }
        capture.stop()
        storageTask?.cancel()
        storageTask = nil
        streamTask?.cancel()
        streamTask = nil
        let audioURL = capture.recordingURL
        let startedAt = recordingStartedAt

        phase = .processing("Finishing transcript")
        Task { [weak self] in
            guard let self, let engine = self.engine else { return }
            // The decode window is five seconds, so without the flush
            // everything said since the last boundary would be lost.
            if let tail = try? await engine.flush(), !tail.isEmpty {
                self.segments.append(contentsOf: tail)
            }

            self.phase = .processing("Saving")
            let title = startedAt.formatted(date: .abbreviated, time: .shortened)
            guard let id = try? await engine.saveSession(title: title, createdAt: startedAt, audioURL: audioURL) else {
                self.phase = .failed("The recording could not be saved.")
                return
            }

            await self.refreshNotes()
            self.segments = []
            self.phase = .ready
            // Replace the recorder with the note it produced: the live
            // preview now, the final transcript once it is finished.
            self.path = [.note(id)]
            self.finishNote(id)
        }
    }

    /// The final transcript: the whole recording again with the accurate
    /// model, then speakers from its words. Queued behind any note still
    /// finishing, so a new recording can start meanwhile.
    ///
    /// With a `language`, the recording is transcribed in it whatever was
    /// detected: for a note whose language was detected wrongly.
    func finishNote(_ id: Int64, language: String? = nil) {
        if language != nil, playingNoteID == id { stopPlayback() }
        let previous = finishChain
        finishChain = Task { [weak self] in
            await previous?.value
            guard let self, let engine = self.engine else { return }
            guard let note = await engine.loadNote(id), let recording = note.audioURL else { return }
            // Time to finish if the user leaves the app; iOS may still stop
            // it, and the note keeps its preview with "Improve transcript".
            let background = UIApplication.shared.beginBackgroundTask(withName: "Finish transcript")
            defer {
                if background != .invalid { UIApplication.shared.endBackgroundTask(background) }
            }
            do {
                try await RecordingFiles.withEngineAudio(recording) { audio in
                    // An imported recording has no live preview to improve: its
                    // transcript is written for the first time.
                    await self.finishSteps(id, engine: engine, audio: audio, fresh: !note.hasText, language: language)
                }
            } catch {
                self.noteError = "The recording could not be read: \(error.localizedDescription)"
            }
            self.finishingNoteID = nil
            self.finishingStep = ""
            await self.settleRecording(id)
            await self.refreshNotes()
            await self.noteChanged()
        }
    }

    /// Improving the transcript, then identifying speakers: `audio` is the
    /// recording decoded for the engine, or nil when it reads the WAV itself.
    private func finishSteps(_ id: Int64, engine: ScribaticEngine, audio: URL?, fresh: Bool,
                             language: String? = nil) async {
            if self.canRefine {
                self.finishing(id, language.map { "Transcribing in \(languageName($0))" }
                                   ?? (fresh ? "Transcribing" : "Improving transcript"), 0)
                let poll = Task { [weak self] in
                    while !Task.isCancelled {
                        try? await Task.sleep(for: .milliseconds(400))
                        guard let self, self.finishingNoteID == id else { continue }
                        self.finishingProgress = engine.refineProgress
                    }
                }
                do {
                    if let language {
                        try await engine.transcribeIn(id, language: language, audio: audio)
                    } else {
                        try await engine.refineTranscript(id, audio: audio)
                    }
                } catch {
                    self.noteError = fresh || language != nil ? "The recording could not be transcribed: \(error)"
                                                              : "The transcript could not be improved: \(error)"
                }
                poll.cancel()
                await self.noteChanged()
            }
            if self.canIdentifySpeakers, SpeakerIdentification.current == .automatic {
                self.finishing(id, "Identifying speakers", -1)
                do {
                    try await engine.identifySpeakers(id, audio: audio)
                } catch {
                    // The transcript is saved either way; speakers can be
                    // identified again from the note while the audio exists.
                    self.noteError = "Speakers could not be identified: \(error)"
                }
            }
    }

    // MARK: - Keeping recordings

    /// A finished note's recording, as "Keep recordings" says: compressed to
    /// M4A, or deleted (the transcript stays either way). A recording that
    /// fails to compress stays as it is, and is tried again next launch.
    private func settleRecording(_ id: Int64) async {
        guard let engine, let note = await engine.loadNote(id), let url = note.audioURL else { return }
        let keep = KeepRecordings.current
        if keep == .untilTranscribed || (keep == .month && note.createdAt < KeepRecordings.monthAgo) {
            if playingNoteID == id { stopPlayback() }
            try? await engine.deleteRecording(id)
            return
        }
        guard !RecordingFiles.isCompressed(url) else { return }
        do {
            let compressed = try await Task.detached(priority: .utility) { try RecordingFiles.compress(url) }.value
            try await engine.replaceRecording(id, with: compressed)
        } catch {
            // Left as WAV: playable, and compressed on a later try.
        }
    }

    /// Every note's recording settled: at launch (recordings made before
    /// compression, and ones past their keeping time) and when the setting
    /// changes. Waits for notes still finishing; never touches one in use.
    func settleAllRecordings() async {
        await finishChain?.value
        guard let engine else { return }
        for summary in await engine.listNotes() where summary.hasAudio && summary.id != finishingNoteID {
            await settleRecording(summary.id)
        }
        await refreshNotes()
        await noteChanged()
    }

    private func finishing(_ id: Int64, _ step: String, _ progress: Float) {
        finishingNoteID = id
        finishingStep = step
        finishingProgress = progress
    }

    // MARK: - Correcting speakers

    /// Every segment of a block to `speaker`; a negative one makes a new speaker.
    func setBlockSpeaker(_ id: Int64, segments: [Int64], speaker: Int32) async {
        guard let engine, let first = segments.first else { return }
        do {
            var target = speaker
            if target < 0 {
                try await engine.setSegmentSpeaker(id, segment: first, speaker: -1)
                guard let landed = await engine.loadNote(id)?.segments.first(where: { $0.segmentId == first })?.speaker else { return }
                target = landed
            }
            for segment in segments where !(speaker < 0 && segment == first) {
                try await engine.setSegmentSpeaker(id, segment: segment, speaker: target)
            }
        } catch {
            noteError = "Could not change the speaker: \(error)"
        }
        await noteChanged()
    }

    func mergeSpeakers(_ id: Int64, speakers: [Int32], into: Int32) async {
        guard let engine else { return }
        do {
            try await engine.mergeSpeakers(id, speakers: speakers, into: into)
        } catch {
            noteError = "Could not merge speakers: \(error)"
        }
        await noteChanged()
    }

    // MARK: - Correcting text

    /// Saves a card's corrected text. False if it could not be saved.
    @discardableResult
    func editText(_ id: Int64, segments: [Int64], text: String) async -> Bool {
        guard let engine else { return false }
        do {
            try await engine.editText(id, segments: segments, text: text)
        } catch {
            noteError = "The correction could not be saved: \(error)"
            return false
        }
        await noteChanged()
        return true
    }

    /// Puts back what recognition wrote for a card.
    func restoreText(_ id: Int64, segments: [Int64]) async {
        guard let engine else { return }
        do {
            try await engine.restoreText(id, segments: segments)
        } catch {
            noteError = "The original text could not be restored: \(error)"
        }
        await noteChanged()
    }

    func setLayout(_ id: Int64, layout: String) async {
        guard let engine else { return }
        do {
            try await engine.setNoteLayout(id, layout: layout)
        } catch {
            noteError = "Could not change the layout: \(error)"
        }
        await noteChanged()
    }

    // MARK: - Notes

    func loadNote(_ id: Int64) async -> NoteDetailValue? {
        await engine?.loadNote(id)
    }

    func identifySpeakers(_ id: Int64, expected: Int32) async {
        guard let engine else { return }
        if playingNoteID == id { stopPlayback() }
        busyNoteID = id
        defer { busyNoteID = nil }
        do {
            let recording = await engine.loadNote(id)?.audioURL
            try await RecordingFiles.withEngineAudio(recording) { audio in
                try await engine.identifySpeakers(id, expected: expected, audio: audio)
            }
        } catch {
            noteError = "Speakers could not be identified: \(error)"
        }
        await noteChanged()
    }

    func renameSpeaker(_ id: Int64, speaker: Int32, name: String) async {
        guard let engine else { return }
        do {
            let trimmed = name.trimmingCharacters(in: .whitespacesAndNewlines)
            try await engine.renameSpeaker(id, speaker: speaker, name: trimmed)
        } catch {
            noteError = "\(error)"
        }
        await noteChanged()
    }

    /// Removes the audio and keeps the transcript.
    func deleteRecording(_ id: Int64) async {
        guard let engine else { return }
        if playingNoteID == id { stopPlayback() }
        do {
            try await engine.deleteRecording(id)
        } catch {
            noteError = "\(error)"
        }
        await noteChanged()
    }

    func deleteNote(_ id: Int64) async {
        guard let engine else { return }
        if playingNoteID == id { stopPlayback() }
        do {
            try await engine.deleteNote(id)
        } catch {
            noteError = "\(error)"
        }
        path.removeAll { $0 == .note(id) }
        await noteChanged()
    }

    func exportTranscript(_ id: Int64, anonymise: Bool) async -> String {
        await engine?.exportTranscript(id, includeTimestamps: true, anonymise: anonymise) ?? ""
    }

    private func noteChanged() async {
        noteRevision += 1
        await refreshNotes()
    }

    // MARK: - Playback

    /// The whole recording from `fromMs`, or one card of it: `fromMs` to
    /// `toMs`, with a moment either side, since word times can sit a little
    /// late or early.
    func play(_ note: NoteDetailValue, fromMs: Int64 = 0, toMs: Int64? = nil) {
        guard let url = note.audioURL else { return }
        stopPlayback()

        do {
            let player = try AVAudioPlayer(contentsOf: url)
            let whole = toMs == nil
            let delegate = PlayerDelegate { [weak self] in
                Task { @MainActor in
                    guard let self else { return }
                    self.stopPlayback()
                    // Played to the end: the next Play starts over.
                    if whole, self.playheadNoteID == note.id { self.playheadMs = 0 }
                }
            }
            player.delegate = delegate
            self.playerDelegate = delegate
            self.player = player
            player.currentTime = whole ? min(max(0, Double(fromMs) / 1000), max(0, player.duration - 0.2))
                                       : max(0, Double(fromMs - 300) / 1000)
            player.play()
            playingNoteID = note.id
            if let toMs {
                playingSpan = fromMs
                let end = Double(toMs + 300) / 1000
                spanTask = Task { [weak self] in
                    while !Task.isCancelled {
                        try? await Task.sleep(for: .milliseconds(100))
                        guard let self, let player = self.player, player.isPlaying else { return }
                        if player.currentTime >= end { self.stopPlayback(); return }
                    }
                }
            } else {
                playheadNoteID = note.id
                playheadMs = Int64(player.currentTime * 1000)
                spanTask = Task { [weak self] in
                    while !Task.isCancelled {
                        try? await Task.sleep(for: .milliseconds(100))
                        guard let self, let player = self.player, player.isPlaying else { return }
                        self.playheadMs = Int64(player.currentTime * 1000)
                    }
                }
            }
        } catch {
            noteError = error.localizedDescription
        }
    }

    /// Play, from where the slider is; or stop there, to go on from later.
    func togglePlayback(_ note: NoteDetailValue) {
        if playingNoteID == note.id { stopPlayback() }
        else { play(note, fromMs: playheadNoteID == note.id ? playheadMs : 0) }
    }

    /// The slider moved to `ms`, or "back 5 s": playback goes on from there if it was going.
    func seek(_ note: NoteDetailValue, to ms: Int64) {
        let to = min(max(0, ms), max(0, note.durationMs))
        if playingNoteID == note.id, playingSpan == nil, let player {
            player.currentTime = Double(to) / 1000
        }
        playheadNoteID = note.id
        playheadMs = to
    }

    func stopPlayback() {
        spanTask?.cancel()
        spanTask = nil
        // Where it had got to, for the whole recording: Play goes on from there.
        if let player, playingNoteID != nil, playingSpan == nil { playheadMs = Int64(player.currentTime * 1000) }
        player?.stop()
        player = nil
        playerDelegate = nil
        playingNoteID = nil
        playingSpan = nil
    }

    // MARK: - Transcript stream

    private func startStreaming() {
        streamTask?.cancel()
        streamTask = Task { [weak self] in
            guard let self, let engine = await self.engine else { return }
            do {
                for try await batch in await engine.transcriptionStream() {
                    let language = await engine.sessionLanguage()
                    await MainActor.run {
                        self.segments.append(contentsOf: batch)
                        self.sessionLanguage = language
                    }
                }
            } catch is CancellationError {
                // Expected on stop.
            } catch {
                await MainActor.run { self.stopAfterFailure("Live transcription stopped: \(error)") }
            }
        }
    }

    /// On backgrounding, which includes the screen locking. A recording keeps
    /// going under the `audio` background mode, so it keeps the engine too:
    /// recording, paused, or still flushing and saving after Stop. Hibernating
    /// then would end the recording and free the model under the flush.
    func hibernate() async {
        switch phase {
        case .recording, .paused, .processing:
            return
        case .starting, .ready, .failed:
            break
        }
        stopPlayback()
        await engine?.hibernate()
    }
}

// MARK: - Add-ons

extension TranscriptionModel: ExtensionHost {
    var runningEngine: ScribaticEngine? { engine }

    func isRebuilding(_ noteID: Int64) -> Bool {
        finishingNoteID == noteID || busyNoteID == noteID
    }

    func modelURL(_ fileName: String) -> URL? {
        installer.catalog.first { $0.fileName == fileName }.flatMap(installer.fileURL(for:))
    }

    func requestModel(_ fileName: String) {
        guard let spec = installer.catalog.first(where: { $0.fileName == fileName }) else { return }
        setModelWanted(spec, true)
    }

    func reloadNotes() {
        Task { await noteChanged() }
    }

    func openNote(_ id: Int64, atMs: Int64) {
        focus = atMs > 0 ? NoteFocus(noteID: id, atMs: atMs) : nil
        path.append(.note(id))
    }

    func showError(_ text: String) {
        noteError = text
    }
}

/// AVAudioPlayer's delegate is an Objective-C protocol, so it cannot be the
/// @MainActor @Observable model itself without dragging isolation into a
/// callback that arrives on an arbitrary queue.
private final class PlayerDelegate: NSObject, AVAudioPlayerDelegate {
    private let onFinish: () -> Void

    init(onFinish: @escaping () -> Void) {
        self.onFinish = onFinish
    }

    func audioPlayerDidFinishPlaying(_ player: AVAudioPlayer, successfully flag: Bool) {
        onFinish()
    }
}
