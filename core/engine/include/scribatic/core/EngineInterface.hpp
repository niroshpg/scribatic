// =============================================================================
//  EngineInterface.hpp — The single public entry point of the shared core.
//
//  This is the *only* header both platforms are permitted to import. iOS reaches
//  it through `apps/ios-swiftui/ScribaticCore/module.modulemap` (direct Swift-C++
//  Interop, no .mm wrapper); Android reaches it through the thin JNI translation
//  unit at `apps/android-compose/app/src/main/cpp/native-lib.cpp`.
//
//  CONCURRENCY CONTRACT
//  --------------------
//  `pushAudio()` is lock-free and realtime-safe: it is the ONLY method callable
//  from an audio callback thread (AVAudioEngine tap / AAudio callback). It never
//  allocates, never locks, and never blocks.
//  Every other method is blocking and MUST be invoked from a background
//  executor — a Swift `Task.detached` / custom actor executor, or a Kotlin
//  `Dispatchers.Default` coroutine. Calling `runTranscriptionPass()` on a main
//  thread will stall the render loop for hundreds of milliseconds and is a
//  programming error, not a performance hint.
//
//  OWNERSHIP CONTRACT
//  ------------------
//  Instances are heap-allocated and reference counted by the host language.
//  Swift adopts them as a SWIFT_SHARED_REFERENCE class so ARC drives the
//  lifetime; Kotlin holds an opaque `long` handle released in `close()`.
// =============================================================================
#pragma once

#include "scribatic/core/Types.hpp"

#include <memory>

#if __has_include(<swift/bridging>)
#  include <swift/bridging>
#else
#  define SWIFT_SHARED_REFERENCE(retain, release)
#  define SWIFT_RETURNS_INDEPENDENT_VALUE
#  define SWIFT_NONCOPYABLE
#endif

namespace scribatic::core {
class EngineInterface;
} // namespace scribatic::core

// Retain/release shims for the Swift importer. These sit at GLOBAL scope on
// purpose: SWIFT_SHARED_REFERENCE resolves the two names it is given in the
// global namespace, and a `scribatic::core::` qualified pair fails to resolve
// with "cannot find retain function". They are declared before the class so
// the attribute can name them.
void scribaticEngineRetain(scribatic::core::EngineInterface* engine) noexcept;
void scribaticEngineRelease(scribatic::core::EngineInterface* engine) noexcept;

namespace scribatic::core {

/// Abstract facade over the whisper.cpp + llama.cpp + SQLite-VSS pipeline.
/// Concrete implementation lives in `src/EngineImpl.cpp`; neither app links
/// against, or can even see, the backend headers.
class SWIFT_SHARED_REFERENCE(scribaticEngineRetain, scribaticEngineRelease) EngineInterface {
public:
    /// Factory. Returns nullptr on failure and writes the reason to `outStatus`.
    /// Does NOT touch the filesystem beyond an existence check — actual weight
    /// loading is deferred to `warmUp()` so construction stays cheap.
    static EngineInterface* create(const EngineConfig& config,
                                   EngineStatus* outStatus) noexcept;

    virtual ~EngineInterface() = default;

    // -- Lifecycle ----------------------------------------------------------
    /// mmap()s both GGUF models, allocates the ggml scratch arenas and primes
    /// the KV cache. Blocking; expect 200–900 ms on an A17/SD8Gen3 class device.
    virtual EngineStatus warmUp() noexcept = 0;

    /// Releases ggml contexts and munmap()s weights while keeping the object
    /// alive. Invoked on `scenePhase == .background` / `onStop()` so the OS
    /// low-memory killer sees a small resident set.
    virtual void hibernate() noexcept = 0;

    [[nodiscard]] virtual EngineState state() const noexcept = 0;

    // -- Realtime audio path (lock-free, callback-thread safe) --------------
    /// Copies `frameCount` mono float samples (16 kHz, [-1, 1]) into the SPSC
    /// ring buffer. Returns AudioBufferOverrun if the consumer has fallen
    /// behind; the caller must drop, never block.
    virtual EngineStatus pushAudio(const float* pcmFrames,
                                   std::size_t frameCount) noexcept = 0;

    // -- Sessions -----------------------------------------------------------
    /// Starts a new recording. Timestamps restart at zero, so they line up
    /// with the recording file the platform is about to write, and the word
    /// timings speaker identification works from are cleared.
    ///
    /// Call BEFORE the audio tap starts: this resets the ring buffer, which is
    /// only safe while nothing is producing into it.
    virtual void beginSession() noexcept = 0;

    /// Persists the session that just finished as a note and returns its id,
    /// or 0 on failure. Call after `flush()`. `audioPath` must sit inside
    /// `EngineConfig::recordingsDirectory`; only its file name is stored.
    ///
    /// Word-level timings are persisted alongside the segments. They never
    /// cross the bridge, but they are what lets speakers be re-identified
    /// later, long after the session that produced them is gone.
    [[nodiscard]] virtual std::int64_t saveSession(const std::string& title,
                                                   std::int64_t createdAt,
                                                   const std::string& audioPath) = 0;

    // -- Inference (background threads only) -------------------------------
    /// Drains the ring buffer and runs one whisper.cpp encode/decode pass.
    ///
    /// Audio is accumulated into a decode window rather than transcribed the
    /// instant it arrives: the caller polls several times a second, and a
    /// fraction of a second of speech gives the decoder almost nothing to work
    /// with. A pass therefore often buffers and returns without producing a
    /// segment, which is not an error.
    virtual EngineStatus runTranscriptionPass() noexcept = 0;

    /// Decodes whatever audio is still buffered, however short.
    ///
    /// Call this when recording stops. Without it the tail of every recording —
    /// anything accumulated since the last full window — is silently discarded,
    /// which reads as the app dropping the end of the last sentence.
    virtual EngineStatus flush() noexcept = 0;

    /// Moves finalised segments out of the engine. Returning by value keeps the
    /// Swift importer on the happy path (no callbacks, no escaping pointers).
    [[nodiscard]] virtual std::vector<TranscriptSegment> drainSegments() = 0;

    /// Stores a summary of the note, replacing any earlier one; empty clears
    /// it. The core writes none itself: summaries come from an add-on, which
    /// reads the transcript through exportTranscript() and saves the result
    /// here, so it is loaded and deleted with the note like the rest of it.
    virtual EngineStatus setNoteSummary(std::int64_t noteId, const std::string& summary) = 0;

    /// Marks the note's summary as written before the transcript last changed,
    /// so the user is offered to summarise again. For an add-on whose
    /// transcript changed while it was writing; the core marks its own edits.
    virtual EngineStatus markNoteSummaryStale(std::int64_t noteId) = 0;

    // -- Final transcript (background threads only) ---------------------------
    /// True when the accurate model is present: after Stop, the whole
    /// recording can be transcribed again with it.
    [[nodiscard]] virtual bool canRefine() const noexcept = 0;
    /// Whether `language` (a whisper code) has a model of its own on the
    /// device, used for it in place of the general one when it is named.
    [[nodiscard]] virtual bool hasLanguageModel(const std::string& language) const noexcept = 0;

    /// Transcribes the note's whole recording again with the accurate model,
    /// in whisper's own 30 s windows with context carried across, and
    /// replaces the live preview with it — segments and word timings both,
    /// so speakers are then identified from the better words. Speakers are
    /// cleared. Blocking: about a third of the recording's length on a
    /// current phone. Own thread: it does not touch the live model, so a new
    /// recording may run meanwhile. Cancellable with `cancelRefine()`.
    ///
    /// `audioPath` is where to read the recording: empty for the note's own
    /// file, which must then be WAV. A finished recording is kept compressed
    /// (M4A, see `replaceRecording`), which the engine does not decode: the
    /// platform decodes it to a 16 kHz mono WAV and passes that here.
    virtual EngineStatus refineTranscript(std::int64_t noteId, const std::string& audioPath) = 0;

    /// As `refineTranscript`, in a language the user names (an ISO 639-1 code
    /// such as "en"): for a recording whose language was detected wrongly.
    /// Nothing is detected; the language becomes the note's and is pinned, so
    /// later passes (identifying speakers, refining again) keep it. The
    /// transcript is replaced, corrections made to it included.
    /// `InferenceFailed` for a code the speech model does not know.
    virtual EngineStatus transcribeIn(std::int64_t noteId, const std::string& audioPath,
                                      const std::string& language) = 0;

    /// 0..1 through the refinement in progress, for the UI to poll.
    [[nodiscard]] virtual float refineProgress() const noexcept = 0;

    virtual void cancelRefine() noexcept = 0;

    // -- Correcting speakers -------------------------------------------------
    /// Gives one segment to `speaker`, or to a new speaker when it is
    /// negative. Speakers left with no segments are removed and the rest
    /// renumbered from 0.
    virtual EngineStatus setSegmentSpeaker(std::int64_t noteId, std::int64_t segmentId,
                                           std::int32_t speaker) = 0;

    /// All of `speakers`' segments go to `into`, which keeps its name.
    virtual EngineStatus mergeSpeakers(std::int64_t noteId, const SpeakerList& speakers,
                                       std::int32_t into) = 0;

    /// "auto", "discussion" or "lecture".
    virtual EngineStatus setNoteLayout(std::int64_t noteId, const std::string& layout) = 0;

    // -- Correcting text -------------------------------------------------------

    /// A card's corrected text. `segmentIds` are the card's segments in order:
    /// the text goes to the first and the rest are emptied, so the card keeps
    /// its start and end, its speaker and its audio. What recognition wrote is
    /// kept the first time a segment is corrected, for restoreText(). Search
    /// and exports use the correction; a summary is marked stale.
    ///
    /// Identifying speakers again or refining the transcript rebuilds the
    /// segments from recognition and so discards corrections: the apps ask
    /// before doing either to a corrected note.
    virtual EngineStatus editText(std::int64_t noteId, const SegmentIdList& segmentIds,
                                  const std::string& text) = 0;

    /// Puts back what recognition wrote on whichever of `segmentIds` were
    /// corrected.
    virtual EngineStatus restoreText(std::int64_t noteId, const SegmentIdList& segmentIds) = 0;

    // -- Language ------------------------------------------------------------
    /// The language recordings are in: an ISO 639-1 code such as "es", or
    /// "auto" to detect it. Detection listens to the first speech of each
    /// recording and keeps that language to the end, so a short or quiet
    /// window cannot switch it mid-recording. Takes effect at the next
    /// beginSession(). An English-only speech model ignores it.
    virtual void setLanguage(const std::string& code) = 0;

    /// The current recording's language: the one set, or the one detected,
    /// or empty while it is still being detected.
    [[nodiscard]] virtual std::string sessionLanguage() = 0;

    // -- Search ----------------------------------------------------------------
    /// Passages containing the query's words, across every note, best first:
    /// the word half of search. Matches word beginnings ("budg" finds
    /// "budget") and speaker names. Each hit says where in its recording it
    /// is, to open the note there.
    [[nodiscard]] virtual std::vector<RetrievalHit> search(const std::string& query,
                                                           std::int32_t topK) = 0;

    /// Every note's passages, or only those whose meaning vector has not been
    /// stored yet: the meaning half of search is computed outside the engine
    /// and stored with them. A passage is rebuilt, losing its vector, whenever
    /// its note's text or speakers change, and deleted with the note.
    [[nodiscard]] virtual std::vector<Passage> passages(bool withoutEmbeddingOnly) = 0;

    /// Stores a passage's meaning vector. A passage rebuilt meanwhile is no
    /// longer there to store it for; that is not an error.
    virtual EngineStatus setPassageEmbedding(std::int64_t passageId, const Embedding& embedding) = 0;

    // -- Speakers (background threads only) --------------------------------
    /// True when the diarization library is linked and both of its models
    /// are present. The UI hides speaker identification when this is false.
    [[nodiscard]] virtual bool canIdentifySpeakers() const noexcept = 0;

    /// Works out who spoke when in the note's recording and re-cuts its
    /// transcript so that every segment belongs to exactly one speaker.
    ///
    /// `expectedSpeakers` is how many people were talking, or 0 to estimate.
    /// Estimating errs towards too many speakers rather than too few: two
    /// labels for one person can be fixed by naming both the same, but one
    /// label covering two people cannot be fixed at all.
    ///
    /// Replaces any earlier identification of this note, including the names
    /// given to its speakers. Needs the recording, so it fails with
    /// RecordingNotFound once the audio has been deleted. Blocking, and NOT
    /// cancellable part-way: the diarization library ignores cancellation.
    /// `audioPath` as for `refineTranscript`.
    virtual EngineStatus identifySpeakers(std::int64_t noteId,
                                          std::int32_t expectedSpeakers,
                                          const std::string& audioPath) = 0;

    /// Names one speaker in one note. An empty name reverts to "Speaker N".
    virtual EngineStatus renameSpeaker(std::int64_t noteId, std::int32_t speaker,
                                       const std::string& name) = 0;

    // -- Notes ---------------------------------------------------------------
    /// Newest first.
    [[nodiscard]] virtual std::vector<NoteSummary> listNotes() = 0;

    [[nodiscard]] virtual NoteDetail loadNote(std::int64_t noteId) = 0;

    /// Deletes the audio file and keeps the transcript. The file goes first
    /// and the reference second, so a crash in between leaves a reference to
    /// a missing file — which the next `warmUp()` clears — rather than an
    /// unreferenced recording nobody can see or delete.
    virtual EngineStatus deleteRecording(std::int64_t noteId) = 0;

    /// Deletes the note, its transcript, its search index rows and its audio.
    virtual EngineStatus deleteNote(std::int64_t noteId) = 0;

    /// Makes `newPath` the note's recording and deletes the old file: how a
    /// finished WAV is swapped for the M4A the platform compressed it to.
    /// `newPath` must be in `EngineConfig::recordingsDirectory`, named as
    /// recordings are ("recording-…" ending .wav or .m4a), and exist. The
    /// reference moves first and the old file goes second; should the app
    /// die in between, `warmUp()` finds a WAV whose M4A a note already has
    /// and deletes it, rather than recovering it as a note of its own.
    virtual EngineStatus replaceRecording(std::int64_t noteId, const std::string& newPath) = 0;

    /// Plain-text transcript for the platform share sheet. The engine never
    /// sends anything anywhere; this only formats text the user then chooses
    /// to hand to another app. `anonymiseSpeakers` replaces every name with
    /// "Speaker N" — for sharing a discussion without identifying anyone.
    [[nodiscard]] virtual std::string exportTranscript(std::int64_t noteId,
                                                       bool includeTimestamps,
                                                       bool anonymiseSpeakers) = 0;

    /// A recording made elsewhere, already converted by the platform to the
    /// apps' own format (16 kHz mono float32 WAV) at `audioPath`, inside
    /// `EngineConfig::recordingsDirectory`, named as recordings are. It
    /// becomes a note with no transcript yet, in the spoken-language setting
    /// ("auto" to detect): refineTranscript() writes the transcript, and
    /// identifySpeakers() the speakers, as after any recording. Returns the
    /// note's id, or 0 if the file is not such a WAV or the note could not
    /// be saved.
    [[nodiscard]] virtual std::int64_t importRecording(const std::string& audioPath,
                                                       const std::string& title,
                                                       std::int64_t createdAt) = 0;

    // -- Backup ----------------------------------------------------------------

    /// Writes every note (transcripts, corrections, speakers, summaries) as a
    /// database at `databasePath`, which must not exist yet. The platform
    /// packs it with the recordings, encrypts the lot with the user's
    /// passphrase and writes it where the user chose; the engine sends
    /// nothing anywhere.
    virtual EngineStatus writeBackup(const std::string& databasePath) = 0;

    /// Restores a backup unpacked by the platform: its database at
    /// `databasePath` and its recordings in `recordingsDirectory`. Notes
    /// already here are skipped; each restored note's recording is moved into
    /// the app's own recordings directory. An older app's backup is brought
    /// to the current schema first.
    virtual RestoreResult restoreBackup(const std::string& databasePath,
                                        const std::string& recordingsDirectory) = 0;

    /// Cooperative cancellation. Safe to call from any thread; the ggml abort
    /// callback observes the flag between graph nodes.
    virtual void requestCancel() noexcept = 0;

protected:
    EngineInterface() = default;
    EngineInterface(const EngineInterface&) = delete;
    EngineInterface& operator=(const EngineInterface&) = delete;
};

/// Every model the app can use, required ones first. Free function, not a
/// method: the setup screen needs it before an engine can be created.
[[nodiscard]] std::vector<ModelSpec> modelCatalog();

/// Human-readable diagnostic for a status code. Useful on both sides of the
/// bridge; avoids duplicating the table in Swift and Kotlin.
[[nodiscard]] std::string describeStatus(EngineStatus status);

} // namespace scribatic::core
