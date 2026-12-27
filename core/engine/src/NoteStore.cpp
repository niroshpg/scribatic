#include "NoteStore.hpp"

#include "TranscriptFormat.hpp"
#include "scribatic/db/Migrations.hpp"
#include "scribatic/db/Queries.hpp"
#include "scribatic/db/Schema.hpp"
#include "sqlite3.h"

#include <cctype>
#include <cstring>
#include <utility>

namespace scribatic::core {
namespace q = scribatic::db::queries;

namespace {

/// A prepared statement that finalizes itself. Every query in the store goes
/// through one; there is no string-built SQL anywhere.
class Statement {
public:
    Statement(sqlite3* db, std::string_view sql) {
        if (sqlite3_prepare_v2(db, sql.data(), static_cast<int>(sql.size()), &stmt_,
                               nullptr) != SQLITE_OK) {
            stmt_ = nullptr;
        }
    }
    ~Statement() { sqlite3_finalize(stmt_); }
    Statement(const Statement&) = delete;
    Statement& operator=(const Statement&) = delete;

    [[nodiscard]] bool ok() const { return stmt_ != nullptr; }

    Statement& bind(int index, std::int64_t value) {
        sqlite3_bind_int64(stmt_, index, value);
        return *this;
    }
    Statement& bind(int index, std::int32_t value) {
        sqlite3_bind_int(stmt_, index, value);
        return *this;
    }
    Statement& bind(int index, double value) {
        sqlite3_bind_double(stmt_, index, value);
        return *this;
    }
    Statement& bind(int index, const std::string& value) {
        sqlite3_bind_text(stmt_, index, value.data(), static_cast<int>(value.size()),
                          SQLITE_TRANSIENT);
        return *this;
    }
    Statement& bindNull(int index) {
        sqlite3_bind_null(stmt_, index);
        return *this;
    }
    /// Packed float32, as stored in chunks.embedding.
    Statement& bind(int index, const Embedding& value) {
        sqlite3_bind_blob(stmt_, index, value.data(), static_cast<int>(value.size() * sizeof(float)),
                          SQLITE_TRANSIENT);
        return *this;
    }

    /// SQLITE_ROW, SQLITE_DONE, or an error code.
    int step() { return ok() ? sqlite3_step(stmt_) : SQLITE_ERROR; }

    /// Runs a statement that returns no rows, then readies it for reuse.
    bool run() {
        const int rc = step();
        sqlite3_reset(stmt_);
        sqlite3_clear_bindings(stmt_);
        return rc == SQLITE_DONE;
    }

    [[nodiscard]] std::int64_t int64(int column) const {
        return sqlite3_column_int64(stmt_, column);
    }
    [[nodiscard]] std::int32_t int32(int column) const {
        return sqlite3_column_int(stmt_, column);
    }
    [[nodiscard]] double real(int column) const { return sqlite3_column_double(stmt_, column); }
    [[nodiscard]] bool isNull(int column) const {
        return sqlite3_column_type(stmt_, column) == SQLITE_NULL;
    }
    [[nodiscard]] std::string text(int column) const {
        const auto* bytes = sqlite3_column_text(stmt_, column);
        return bytes != nullptr ? reinterpret_cast<const char*>(bytes) : std::string();
    }
    [[nodiscard]] Embedding floats(int column) const {
        const auto* bytes = sqlite3_column_blob(stmt_, column);
        const int size = sqlite3_column_bytes(stmt_, column);
        Embedding out(static_cast<std::size_t>(size) / sizeof(float));
        if (bytes != nullptr && !out.empty()) { std::memcpy(out.data(), bytes, out.size() * sizeof(float)); }
        return out;
    }

private:
    sqlite3_stmt* stmt_ = nullptr;
};

/// Any change to the transcript or its speakers: a summary written before it
/// no longer matches, and is marked so until it is written again.
bool markSummaryStale(sqlite3* db, std::int64_t noteId) {
    Statement stale(db, q::kMarkSummaryStale);
    return stale.bind(1, noteId).run();
}

bool exec(sqlite3* db, std::string_view sql) {
    const std::string owned(sql);   // sqlite3_exec needs NUL termination
    return sqlite3_exec(db, owned.c_str(), nullptr, nullptr, nullptr) == SQLITE_OK;
}

/// Rolls back unless committed. Keeps every early return in a write path from
/// leaving a transaction open on the connection.
class Transaction {
public:
    explicit Transaction(sqlite3* db) : db_(db), open_(exec(db, "BEGIN IMMEDIATE;")) {}
    ~Transaction() {
        if (open_) { exec(db_, "ROLLBACK;"); }
    }
    [[nodiscard]] bool began() const { return open_; }
    bool commit() {
        if (!open_) { return false; }
        open_ = false;
        return exec(db_, "COMMIT;");
    }

private:
    sqlite3* db_;
    bool     open_;
};

std::int32_t userVersion(sqlite3* db) {
    Statement statement(db, "PRAGMA user_version;");
    return statement.step() == SQLITE_ROW ? statement.int32(0) : -1;
}

} // namespace

NoteStore::~NoteStore() { close(); }

EngineStatus NoteStore::open(const std::string& path) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (db_ != nullptr) { return EngineStatus::Ok; }

    const int flags = SQLITE_OPEN_READWRITE | SQLITE_OPEN_CREATE | SQLITE_OPEN_FULLMUTEX;
    if (sqlite3_open_v2(path.c_str(), &db_, flags, nullptr) != SQLITE_OK) {
        sqlite3_close(db_);
        db_ = nullptr;
        return EngineStatus::DatabaseFailed;
    }
    if (!exec(db_, db::kPragmas)) {
        close();
        return EngineStatus::DatabaseFailed;
    }
    const EngineStatus status = migrate();
    if (status != EngineStatus::Ok) {
        sqlite3_close(db_);
        db_ = nullptr;
    }
    return status;
}

EngineStatus NoteStore::migrate() {
    Transaction transaction(db_);
    if (!transaction.began()) { return EngineStatus::DatabaseFailed; }

    std::int32_t version = userVersion(db_);
    if (version < 0) { return EngineStatus::DatabaseFailed; }
    const std::int32_t opened = version;

    if (version == 0) {
        for (const auto statement : db::kBootstrapStatements) {
            if (!exec(db_, statement)) { return EngineStatus::DatabaseFailed; }
        }
        version = 1;
    }
    for (const auto& migration : db::migrations()) {
        if (migration.fromVersion < version) { continue; }
        if (migration.fromVersion != version || !exec(db_, migration.statements)) {
            return EngineStatus::DatabaseFailed;
        }
        version = migration.fromVersion + 1;
    }
    if (version != db::kSchemaVersion) { return EngineStatus::DatabaseFailed; }

    // Schema 5 gave chunks their times; ones written before have none.
    if (opened >= 1 && opened < 5) {
        std::vector<std::int64_t> ids;
        Statement notes(db_, "SELECT id FROM notes;");
        while (notes.step() == SQLITE_ROW) { ids.push_back(notes.int64(0)); }
        for (const std::int64_t id : ids) {
            if (rebuildChunks(id) != EngineStatus::Ok) { return EngineStatus::DatabaseFailed; }
        }
    }

    // PRAGMA takes no bound parameters; the value is a compile-time integer.
    const std::string setVersion = "PRAGMA user_version = " + std::to_string(version) + ";";
    if (!exec(db_, setVersion)) { return EngineStatus::DatabaseFailed; }
    return transaction.commit() ? EngineStatus::Ok : EngineStatus::DatabaseFailed;
}

void NoteStore::close() {
    if (db_ != nullptr) {
        sqlite3_close(db_);
        db_ = nullptr;
    }
}

bool NoteStore::isOpen() {
    std::lock_guard<std::mutex> lock(mutex_);
    return db_ != nullptr;
}

std::int64_t NoteStore::insertNote(const std::string& title, std::int64_t createdAt,
                                   std::int64_t durationMs, const std::string& audioName,
                                   const std::vector<TranscriptSegment>& segments,
                                   const std::vector<WordTiming>& words,
                                   const std::string& language) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (db_ == nullptr) { return 0; }

    Transaction transaction(db_);
    if (!transaction.began()) { return 0; }

    Statement note(db_, q::kInsertNote);
    note.bind(1, title).bind(2, createdAt).bind(3, durationMs).bind(4, language.empty() ? std::string("en") : language);
    if (audioName.empty()) {
        note.bindNull(5);
    } else {
        note.bind(5, audioName);
    }
    if (!note.run()) { return 0; }
    const std::int64_t noteId = sqlite3_last_insert_rowid(db_);

    Statement segment(db_, q::kInsertSegment);
    for (const auto& s : segments) {
        segment.bind(1, noteId).bind(2, s.startMs).bind(3, s.endMs).bind(4, s.text)
            .bind(5, static_cast<double>(s.confidence)).bind(6, s.speaker);
        if (!segment.run()) { return 0; }
    }

    Statement word(db_, q::kInsertWord);
    std::int64_t ordinal = 0;
    for (const auto& w : words) {
        word.bind(1, noteId).bind(2, ordinal++).bind(3, w.segment).bind(4, w.startMs)
            .bind(5, w.endMs).bind(6, w.text).bind(7, static_cast<double>(w.probability));
        if (!word.run()) { return 0; }
    }

    if (rebuildChunks(noteId) != EngineStatus::Ok) { return 0; }
    return transaction.commit() ? noteId : 0;
}

std::vector<NoteSummary> NoteStore::list() {
    std::lock_guard<std::mutex> lock(mutex_);
    std::vector<NoteSummary> out;
    if (db_ == nullptr) { return out; }

    Statement statement(db_, q::kListNotes);
    while (statement.step() == SQLITE_ROW) {
        NoteSummary summary;
        summary.id           = statement.int64(0);
        summary.title        = statement.text(1);
        summary.createdAt    = statement.int64(2);
        summary.durationMs   = statement.int64(3);
        summary.hasAudio     = statement.int32(4) != 0;
        summary.speakerCount = statement.int32(5);
        summary.preview      = statement.text(6);
        out.push_back(std::move(summary));
    }
    return out;
}

NoteDetail NoteStore::load(std::int64_t noteId, const std::string& recordingsDirectory) {
    std::lock_guard<std::mutex> lock(mutex_);
    return loadLocked(noteId, recordingsDirectory);
}

NoteDetail NoteStore::loadLocked(std::int64_t noteId, const std::string& recordingsDirectory) {
    NoteDetail detail;
    if (db_ == nullptr) { return detail; }

    Statement note(db_, q::kLoadNote);
    note.bind(1, noteId);
    if (note.step() != SQLITE_ROW) { return detail; }
    detail.id           = note.int64(0);
    detail.title        = note.text(1);
    detail.createdAt    = note.int64(2);
    detail.durationMs   = note.int64(3);
    if (!note.isNull(4) && !recordingsDirectory.empty()) {
        detail.audioPath = recordingsDirectory + "/" + note.text(4);
    }
    detail.speakerCount = note.int32(5);
    detail.language     = note.text(7);
    if (!note.isNull(6)) { detail.summary = note.text(6); }
    detail.layout       = note.text(8);
    detail.refined      = note.int32(9) != 0;
    detail.summaryStale = note.int32(10) != 0;
    detail.languagePinned = note.int32(11) != 0;

    Statement speakers(db_, q::kLoadSpeakers);
    speakers.bind(1, noteId);
    while (speakers.step() == SQLITE_ROW) {
        SpeakerLabel label;
        label.index = speakers.int32(0);
        label.name  = speakers.text(1);
        detail.speakers.push_back(std::move(label));
    }
    resolveDisplayNames(detail.speakers);

    Statement segments(db_, q::kLoadSegments);
    segments.bind(1, noteId);
    while (segments.step() == SQLITE_ROW) {
        TranscriptSegment segment;
        segment.startMs    = segments.int64(0);
        segment.endMs      = segments.int64(1);
        segment.text       = segments.text(2);
        segment.confidence = static_cast<float>(segments.real(3));
        segment.speaker    = segments.int32(4);
        segment.id         = segments.int64(5);
        segment.edited     = !segments.isNull(6);
        if (segment.edited) { segment.original = segments.text(6); }
        segment.isFinal    = true;
        detail.segments.push_back(std::move(segment));
    }
    return detail;
}

std::vector<WordTiming> NoteStore::words(std::int64_t noteId) {
    std::lock_guard<std::mutex> lock(mutex_);
    std::vector<WordTiming> out;
    if (db_ == nullptr) { return out; }

    Statement statement(db_, q::kLoadWords);
    statement.bind(1, noteId);
    while (statement.step() == SQLITE_ROW) {
        WordTiming word;
        word.segment     = statement.int32(0);
        word.startMs     = statement.int64(1);
        word.endMs       = statement.int64(2);
        word.text        = statement.text(3);
        word.probability = static_cast<float>(statement.real(4));
        out.push_back(std::move(word));
    }
    return out;
}

EngineStatus NoteStore::replaceTranscript(std::int64_t noteId,
                                          const std::vector<TranscriptSegment>& segments,
                                          std::int32_t speakerCount) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (db_ == nullptr) { return EngineStatus::DatabaseFailed; }

    Transaction transaction(db_);
    if (!transaction.began()) { return EngineStatus::DatabaseFailed; }

    for (const auto sql : {q::kDeleteSegments, q::kDeleteSpeakers}) {
        Statement clear(db_, sql);
        if (!clear.bind(1, noteId).run()) { return EngineStatus::DatabaseFailed; }
    }

    Statement segment(db_, q::kInsertSegment);
    for (const auto& s : segments) {
        segment.bind(1, noteId).bind(2, s.startMs).bind(3, s.endMs).bind(4, s.text)
            .bind(5, static_cast<double>(s.confidence)).bind(6, s.speaker);
        if (!segment.run()) { return EngineStatus::DatabaseFailed; }
    }

    Statement speaker(db_, q::kInsertSpeaker);
    for (std::int32_t index = 0; index < speakerCount; ++index) {
        if (!speaker.bind(1, noteId).bind(2, index).run()) {
            return EngineStatus::DatabaseFailed;
        }
    }

    Statement count(db_, q::kUpdateSpeakerCount);
    if (!count.bind(1, speakerCount).bind(2, noteId).run() || !markSummaryStale(db_, noteId)) {
        return EngineStatus::DatabaseFailed;
    }

    if (rebuildChunks(noteId) != EngineStatus::Ok) { return EngineStatus::DatabaseFailed; }
    return transaction.commit() ? EngineStatus::Ok : EngineStatus::DatabaseFailed;
}

EngineStatus NoteStore::renameSpeaker(std::int64_t noteId, std::int32_t speaker,
                                      const std::string& name) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (db_ == nullptr) { return EngineStatus::DatabaseFailed; }

    Transaction transaction(db_);
    if (!transaction.began()) { return EngineStatus::DatabaseFailed; }

    Statement rename(db_, q::kRenameSpeaker);
    if (!rename.bind(1, name).bind(2, noteId).bind(3, speaker).run() ||
        sqlite3_changes(db_) != 1 || !markSummaryStale(db_, noteId)) {
        return EngineStatus::DatabaseFailed;
    }
    // Names are part of the indexed text, so a rename re-indexes the note.
    if (rebuildChunks(noteId) != EngineStatus::Ok) { return EngineStatus::DatabaseFailed; }
    return transaction.commit() ? EngineStatus::Ok : EngineStatus::DatabaseFailed;
}

EngineStatus NoteStore::setSummary(std::int64_t noteId, const std::string& summary) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (db_ == nullptr) { return EngineStatus::DatabaseFailed; }
    Statement update(db_, q::kSetSummary);
    if (summary.empty()) {
        update.bindNull(1);
    } else {
        update.bind(1, summary);
    }
    if (!update.bind(2, noteId).run() || sqlite3_changes(db_) != 1) {
        return EngineStatus::DatabaseFailed;
    }
    return EngineStatus::Ok;
}

EngineStatus NoteStore::markNoteSummaryStale(std::int64_t noteId) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (db_ == nullptr) { return EngineStatus::DatabaseFailed; }
    return markSummaryStale(db_, noteId) ? EngineStatus::Ok : EngineStatus::DatabaseFailed;
}

EngineStatus NoteStore::replaceWithRefined(std::int64_t noteId,
                                          const std::vector<TranscriptSegment>& segments,
                                          const std::vector<WordTiming>& words,
                                          const std::string& language, bool pinLanguage) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (db_ == nullptr) { return EngineStatus::DatabaseFailed; }
    Transaction transaction(db_);
    if (!transaction.began()) { return EngineStatus::DatabaseFailed; }
    for (const auto sql : {q::kDeleteSegments, q::kDeleteSpeakers, q::kDeleteWords}) {
        Statement clear(db_, sql);
        if (!clear.bind(1, noteId).run()) { return EngineStatus::DatabaseFailed; }
    }
    Statement segment(db_, q::kInsertSegment);
    for (const auto& s : segments) {
        segment.bind(1, noteId).bind(2, s.startMs).bind(3, s.endMs).bind(4, s.text)
            .bind(5, static_cast<double>(s.confidence)).bind(6, std::int32_t{-1});
        if (!segment.run()) { return EngineStatus::DatabaseFailed; }
    }
    Statement word(db_, q::kInsertWord);
    std::int64_t ordinal = 0;
    for (const auto& w : words) {
        word.bind(1, noteId).bind(2, ordinal++).bind(3, w.segment).bind(4, w.startMs)
            .bind(5, w.endMs).bind(6, w.text).bind(7, static_cast<double>(w.probability));
        if (!word.run()) { return EngineStatus::DatabaseFailed; }
    }
    Statement count(db_, q::kUpdateSpeakerCount);
    Statement refined(db_, q::kSetRefined);
    if (!count.bind(1, std::int32_t{0}).bind(2, noteId).run() ||
        !refined.bind(1, std::int32_t{1}).bind(2, noteId).run() || !markSummaryStale(db_, noteId)) {
        return EngineStatus::DatabaseFailed;
    }
    if (!language.empty()) {
        Statement locale(db_, pinLanguage ? q::kSetLocalePinned : q::kSetLocale);
        if (!locale.bind(1, language).bind(2, noteId).run()) { return EngineStatus::DatabaseFailed; }
    }
    if (rebuildChunks(noteId) != EngineStatus::Ok) { return EngineStatus::DatabaseFailed; }
    return transaction.commit() ? EngineStatus::Ok : EngineStatus::DatabaseFailed;
}

EngineStatus NoteStore::compactSpeakers(std::int64_t noteId) {
    // Speakers nobody's segments point at any more go; the rest are numbered
    // 0..n-1 again, so default labels never skip ("Speaker 1", "Speaker 3").
    {
        Statement unused(db_, "DELETE FROM speakers WHERE note_id = ? AND idx NOT IN "
                              "(SELECT DISTINCT speaker FROM segments WHERE note_id = ? AND speaker >= 0);");
        if (!unused.bind(1, noteId).bind(2, noteId).run()) { return EngineStatus::DatabaseFailed; }
    }
    std::vector<std::int32_t> indices;
    {
        Statement list(db_, "SELECT idx FROM speakers WHERE note_id = ? ORDER BY idx;");
        list.bind(1, noteId);
        while (list.step() == SQLITE_ROW) { indices.push_back(list.int32(0)); }
    }
    // Ascending, so each new index is free: it is below every old one left.
    for (std::int32_t k = 0; k < static_cast<std::int32_t>(indices.size()); ++k) {
        const std::int32_t old = indices[static_cast<std::size_t>(k)];
        if (old == k) { continue; }
        Statement moveSegments(db_, q::kMoveSpeaker);
        Statement renumber(db_, "UPDATE speakers SET idx = ? WHERE note_id = ? AND idx = ?;");
        if (!moveSegments.bind(1, k).bind(2, noteId).bind(3, old).run() ||
            !renumber.bind(1, k).bind(2, noteId).bind(3, old).run()) {
            return EngineStatus::DatabaseFailed;
        }
    }
    Statement count(db_, q::kUpdateSpeakerCount);
    if (!count.bind(1, static_cast<std::int32_t>(indices.size())).bind(2, noteId).run() ||
        !markSummaryStale(db_, noteId)) {
        return EngineStatus::DatabaseFailed;
    }
    return rebuildChunks(noteId);
}

EngineStatus NoteStore::setSegmentSpeaker(std::int64_t noteId, std::int64_t segmentId,
                                          std::int32_t speaker, std::int32_t* outSpeaker) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (db_ == nullptr) { return EngineStatus::DatabaseFailed; }
    Transaction transaction(db_);
    if (!transaction.began()) { return EngineStatus::DatabaseFailed; }
    if (speaker < 0) {
        Statement max(db_, q::kMaxSpeaker);
        max.bind(1, noteId);
        speaker = max.step() == SQLITE_ROW ? max.int32(0) + 1 : 0;
        Statement add(db_, q::kInsertSpeaker);
        if (!add.bind(1, noteId).bind(2, speaker).run()) { return EngineStatus::DatabaseFailed; }
    }
    Statement update(db_, q::kSetSegmentSpeaker);
    if (!update.bind(1, speaker).bind(2, segmentId).bind(3, noteId).run() || sqlite3_changes(db_) != 1) {
        return EngineStatus::DatabaseFailed;
    }
    // Where the segment's speaker lands once the rest are renumbered: after
    // every speaker below it that still has segments.
    std::int32_t landed = 0;
    {
        Statement below(db_, "SELECT COUNT(DISTINCT speaker) FROM segments "
                             "WHERE note_id = ? AND speaker >= 0 AND speaker < ?;");
        below.bind(1, noteId).bind(2, speaker);
        if (below.step() == SQLITE_ROW) { landed = below.int32(0); }
    }
    if (compactSpeakers(noteId) != EngineStatus::Ok) { return EngineStatus::DatabaseFailed; }
    if (outSpeaker != nullptr) { *outSpeaker = landed; }
    return transaction.commit() ? EngineStatus::Ok : EngineStatus::DatabaseFailed;
}

EngineStatus NoteStore::mergeSpeakers(std::int64_t noteId, const std::vector<std::int32_t>& speakers,
                                      std::int32_t into) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (db_ == nullptr) { return EngineStatus::DatabaseFailed; }
    Transaction transaction(db_);
    if (!transaction.began()) { return EngineStatus::DatabaseFailed; }
    for (const std::int32_t from : speakers) {
        if (from == into) { continue; }
        Statement move(db_, q::kMoveSpeaker);
        Statement remove(db_, q::kDeleteSpeaker);
        if (!move.bind(1, into).bind(2, noteId).bind(3, from).run() ||
            !remove.bind(1, noteId).bind(2, from).run()) {
            return EngineStatus::DatabaseFailed;
        }
    }
    if (compactSpeakers(noteId) != EngineStatus::Ok) { return EngineStatus::DatabaseFailed; }
    return transaction.commit() ? EngineStatus::Ok : EngineStatus::DatabaseFailed;
}

EngineStatus NoteStore::setLayout(std::int64_t noteId, const std::string& layout) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (db_ == nullptr) { return EngineStatus::DatabaseFailed; }
    Statement update(db_, q::kSetLayout);
    if (!update.bind(1, layout).bind(2, noteId).run() || sqlite3_changes(db_) != 1) {
        return EngineStatus::DatabaseFailed;
    }
    return EngineStatus::Ok;
}

EngineStatus NoteStore::editText(std::int64_t noteId, const std::vector<std::int64_t>& segmentIds,
                                 const std::string& text) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (db_ == nullptr || segmentIds.empty()) { return EngineStatus::DatabaseFailed; }
    Transaction transaction(db_);
    if (!transaction.began()) { return EngineStatus::DatabaseFailed; }
    for (std::size_t k = 0; k < segmentIds.size(); ++k) {
        Statement update(db_, q::kEditSegmentText);
        if (!update.bind(1, k == 0 ? text : std::string()).bind(2, segmentIds[k]).bind(3, noteId).run() ||
            sqlite3_changes(db_) != 1) {
            return EngineStatus::DatabaseFailed;
        }
    }
    if (!markSummaryStale(db_, noteId) || rebuildChunks(noteId) != EngineStatus::Ok) {
        return EngineStatus::DatabaseFailed;
    }
    return transaction.commit() ? EngineStatus::Ok : EngineStatus::DatabaseFailed;
}

EngineStatus NoteStore::restoreText(std::int64_t noteId, const std::vector<std::int64_t>& segmentIds) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (db_ == nullptr) { return EngineStatus::DatabaseFailed; }
    Transaction transaction(db_);
    if (!transaction.began()) { return EngineStatus::DatabaseFailed; }
    for (const std::int64_t id : segmentIds) {
        Statement restore(db_, q::kRestoreSegmentText);
        if (!restore.bind(1, id).bind(2, noteId).run()) { return EngineStatus::DatabaseFailed; }
    }
    if (!markSummaryStale(db_, noteId) || rebuildChunks(noteId) != EngineStatus::Ok) {
        return EngineStatus::DatabaseFailed;
    }
    return transaction.commit() ? EngineStatus::Ok : EngineStatus::DatabaseFailed;
}

EngineStatus NoteStore::snapshot(const std::string& path) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (db_ == nullptr) { return EngineStatus::DatabaseFailed; }
    Statement vacuum(db_, "VACUUM INTO ?;");
    return vacuum.bind(1, path).run() ? EngineStatus::Ok : EngineStatus::DatabaseFailed;
}

EngineStatus NoteStore::restoreFrom(const std::string& path, std::vector<RestoredNote>* restored,
                                    std::int32_t* skipped) {
    {
        // Opening migrates: an older app's backup comes up to this schema.
        NoteStore backup;
        if (backup.open(path) != EngineStatus::Ok) { return EngineStatus::DatabaseFailed; }
    }
    std::lock_guard<std::mutex> lock(mutex_);
    if (db_ == nullptr) { return EngineStatus::DatabaseFailed; }
    {
        Statement attach(db_, "ATTACH DATABASE ? AS backup;");
        if (!attach.bind(1, path).run()) { return EngineStatus::DatabaseFailed; }
    }
    struct Detach {
        sqlite3* db;
        ~Detach() { exec(db, "DETACH DATABASE backup;"); }
    } detachAtEnd{db_};

    Transaction transaction(db_);
    if (!transaction.began()) { return EngineStatus::DatabaseFailed; }

    std::vector<std::pair<std::int64_t, std::string>> candidates;
    {
        Statement notes(db_, "SELECT b.id, COALESCE(b.audio_path, '') FROM backup.notes b "
                             "WHERE NOT EXISTS (SELECT 1 FROM main.notes m WHERE m.title = b.title "
                             "AND m.created_at = b.created_at AND m.duration_ms = b.duration_ms) "
                             "ORDER BY b.created_at, b.id;");
        while (notes.step() == SQLITE_ROW) { candidates.emplace_back(notes.int64(0), notes.text(1)); }
    }
    {
        Statement total(db_, "SELECT COUNT(*) FROM backup.notes;");
        const std::int32_t all = total.step() == SQLITE_ROW ? total.int32(0) : 0;
        if (skipped != nullptr) { *skipped = all - static_cast<std::int32_t>(candidates.size()); }
    }

    std::vector<RestoredNote> added;
    for (const auto& [from, audio] : candidates) {
        Statement note(db_, "INSERT INTO main.notes(title, created_at, duration_ms, locale, summary, "
                            "speaker_count, layout, refined, summary_stale, locale_pinned) "
                            "SELECT title, created_at, duration_ms, locale, summary, speaker_count, layout, "
                            "refined, summary_stale, locale_pinned FROM backup.notes WHERE id = ?;");
        if (!note.bind(1, from).run()) { return EngineStatus::DatabaseFailed; }
        const std::int64_t to = sqlite3_last_insert_rowid(db_);
        for (const char* sql : {
                 "INSERT INTO main.segments(note_id, start_ms, end_ms, text, confidence, speaker, original_text) "
                 "SELECT ?, start_ms, end_ms, text, confidence, speaker, original_text FROM backup.segments "
                 "WHERE note_id = ? ORDER BY start_ms, id;",
                 "INSERT INTO main.speakers(note_id, idx, name) "
                 "SELECT ?, idx, name FROM backup.speakers WHERE note_id = ?;",
                 "INSERT INTO main.words(note_id, ordinal, segment, start_ms, end_ms, text, probability) "
                 "SELECT ?, ordinal, segment, start_ms, end_ms, text, probability FROM backup.words "
                 "WHERE note_id = ?;"}) {
            Statement copy(db_, sql);
            if (!copy.bind(1, to).bind(2, from).run()) { return EngineStatus::DatabaseFailed; }
        }
        if (rebuildChunks(to) != EngineStatus::Ok) { return EngineStatus::DatabaseFailed; }
        added.push_back({to, audio});
    }
    if (!transaction.commit()) { return EngineStatus::DatabaseFailed; }
    if (restored != nullptr) { *restored = std::move(added); }
    return EngineStatus::Ok;
}

EngineStatus NoteStore::setAudio(std::int64_t noteId, const std::string& audioName) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (db_ == nullptr) { return EngineStatus::DatabaseFailed; }
    Statement update(db_, "UPDATE notes SET audio_path = ? WHERE id = ?;");
    return update.bind(1, audioName).bind(2, noteId).run() && sqlite3_changes(db_) == 1
               ? EngineStatus::Ok : EngineStatus::DatabaseFailed;
}

std::vector<Passage> NoteStore::passages(bool withoutEmbeddingOnly) {
    std::lock_guard<std::mutex> lock(mutex_);
    std::vector<Passage> out;
    if (db_ == nullptr) { return out; }
    Statement rows(db_, withoutEmbeddingOnly ? q::kLoadPassagesWithoutEmbedding : q::kLoadPassages);
    while (rows.step() == SQLITE_ROW) {
        Passage passage;
        passage.id = rows.int64(0);
        passage.noteId = rows.int64(1);
        passage.startMs = rows.int64(2);
        passage.endMs = rows.int64(3);
        passage.text = rows.text(4);
        if (!rows.isNull(5)) { passage.embedding = rows.floats(5); }
        out.push_back(std::move(passage));
    }
    return out;
}

EngineStatus NoteStore::setPassageEmbedding(std::int64_t passageId, const Embedding& embedding) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (db_ == nullptr || embedding.empty()) { return EngineStatus::DatabaseFailed; }
    Statement update(db_, q::kSetChunkEmbedding);
    // No row changed is not an error: the passage was rebuilt meanwhile, and
    // its replacement will be embedded in turn.
    return update.bind(1, embedding).bind(2, passageId).run() ? EngineStatus::Ok : EngineStatus::DatabaseFailed;
}

std::vector<RetrievalHit> NoteStore::searchWords(const std::string& query, std::int32_t topK) {
    std::lock_guard<std::mutex> lock(mutex_);
    std::vector<RetrievalHit> out;
    if (db_ == nullptr || topK <= 0) { return out; }
    // Each word quoted, so what the user typed is only ever words, never FTS5
    // syntax; a prefix match on each, and OR between them, so bm25 ranks the
    // passages with more of the words first.
    std::string match;
    std::string word;
    const auto flush = [&] {
        if (word.empty()) { return; }
        if (!match.empty()) { match += " OR "; }
        match += "\"" + word + "\"*";
        word.clear();
    };
    for (const char c : query) {
        const auto byte = static_cast<unsigned char>(c);
        if (byte >= 0x80 || std::isalnum(byte) != 0) { word += c; } else { flush(); }
    }
    flush();
    if (match.empty()) { return out; }

    Statement rows(db_, q::kLexicalSearch);
    rows.bind(1, match).bind(2, topK);
    while (rows.step() == SQLITE_ROW) {
        RetrievalHit hit;
        hit.noteId = rows.int64(0);
        hit.chunkId = rows.int64(1);
        hit.startMs = rows.int64(2);
        hit.endMs = rows.int64(3);
        hit.snippet = rows.text(4);
        hit.score = static_cast<float>(-rows.real(5));   // bm25: lower is better
        out.push_back(std::move(hit));
    }
    return out;
}

std::string NoteStore::audioName(std::int64_t noteId) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (db_ == nullptr) { return {}; }
    Statement statement(db_, q::kNoteAudio);
    statement.bind(1, noteId);
    return statement.step() == SQLITE_ROW ? statement.text(0) : std::string();
}

EngineStatus NoteStore::clearAudio(std::int64_t noteId) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (db_ == nullptr) { return EngineStatus::DatabaseFailed; }
    Statement statement(db_, q::kClearAudio);
    return statement.bind(1, noteId).run() ? EngineStatus::Ok : EngineStatus::DatabaseFailed;
}

EngineStatus NoteStore::deleteNote(std::int64_t noteId, std::string* audioName) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (db_ == nullptr) { return EngineStatus::DatabaseFailed; }

    Transaction transaction(db_);
    if (!transaction.began()) { return EngineStatus::DatabaseFailed; }

    Statement audio(db_, q::kNoteAudio);
    audio.bind(1, noteId);
    const std::string name = audio.step() == SQLITE_ROW ? audio.text(0) : std::string();

    Statement remove(db_, q::kDeleteNoteCascade);
    if (!remove.bind(1, noteId).run()) { return EngineStatus::DatabaseFailed; }
    if (!transaction.commit()) { return EngineStatus::DatabaseFailed; }

    if (audioName != nullptr) { *audioName = name; }
    return EngineStatus::Ok;
}

std::vector<NoteStore::AudioReference> NoteStore::audioReferences() {
    std::lock_guard<std::mutex> lock(mutex_);
    std::vector<AudioReference> out;
    if (db_ == nullptr) { return out; }
    Statement statement(db_, q::kReferencedAudio);
    while (statement.step() == SQLITE_ROW) {
        out.push_back({statement.int64(0), statement.text(1)});
    }
    return out;
}

EngineStatus NoteStore::rebuildChunks(std::int64_t noteId) {
    Statement clear(db_, q::kDeleteChunks);
    if (!clear.bind(1, noteId).run()) { return EngineStatus::DatabaseFailed; }

    const NoteDetail detail = loadLocked(noteId, {});
    Statement insert(db_, q::kInsertChunk);
    std::int32_t ordinal = 0;
    for (const auto& passage : buildPassages(detail)) {
        if (!insert.bind(1, noteId).bind(2, ordinal++).bind(3, passage.text)
                 .bind(4, passage.startMs).bind(5, passage.endMs).run()) {
            return EngineStatus::DatabaseFailed;
        }
    }
    return EngineStatus::Ok;
}

} // namespace scribatic::core
