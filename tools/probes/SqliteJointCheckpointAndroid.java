package dev.notecore.probes;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.net.Uri;
import android.os.Bundle;
import android.os.Process;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructStat;
import dev.notecore.document.PagedPreviewCodec;
import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONObject;

/** Self-targeted, disposable API 26 instrumentation with checkpoint storage in its own cache. */
public final class SqliteJointCheckpointAndroid extends Instrumentation {
    private static final String OP = "attach-legacy";
    private static final int SEGMENT = 256 * 1024;
    private static final long SEGMENT_MAGIC = 0x53324348554e3100L;
    private static final String READER_LOCK = "snapshot-owner.lock";
    private static final String READER_PREFIX = "snapshot-reader/";
    private boolean segmented;
    private String stage, scope;
    private Integer directorySyncErrno;

    private static final class Refused extends Exception {
        final String status;
        Refused(String status) { super(status); this.status = status; }
        Refused(String status, Throwable cause) { super(status, cause); this.status = status; }
    }

    private static void require(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    private static byte[] digest(byte[] data) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(data);
    }

    private static String hex(byte[] data) {
        char[] output = new char[2 * data.length];
        String digits = "0123456789abcdef";
        for (int index = 0; index < data.length; index++) {
            output[2 * index] = digits.charAt((data[index] & 255) >> 4);
            output[2 * index + 1] = digits.charAt(data[index] & 15);
        }
        return new String(output);
    }

    private static String text(SQLiteDatabase db, String sql, String... args) {
        try (Cursor cursor = db.rawQuery(sql, args)) {
            return cursor.moveToFirst() ? cursor.getString(0) : null;
        }
    }

    private static byte[] blob(SQLiteDatabase db, String sql, String id) {
        try (Cursor cursor = db.rawQuery(sql, new String[]{id})) {
            return cursor.moveToFirst() ? cursor.getBlob(0) : null;
        }
    }

    private static void checkWriter(SQLiteDatabase db) {
        require("wal".equals(text(db, "PRAGMA journal_mode")), "WAL writer");
        require("2".equals(text(db, "PRAGMA synchronous")), "FULL writer");
        require("1".equals(text(db, "PRAGMA foreign_keys")), "foreign-key enforcement");
    }

    private static final class Checkpoint {
        final String id, identity;
        final long revision;
        final byte[] original, canonical, originalSha, canonicalSha, storedBody, storedSha;

        Checkpoint(Path file, boolean segmented) throws Exception {
            if (segmented) require(Files.size(file) > 0 && Files.size(file) <= 4 * 1024 * 1024, "fixture source limit");
            original = Files.readAllBytes(file);
            String content = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(original)).toString();
            PagedPreviewCodec codec = PagedPreviewCodec.INSTANCE;
            dev.notecore.document.DocumentRoot root = codec.decode(content);
            id = root.getId().getValue();
            revision = root.getRevision();
            canonical = codec.encode(root).getBytes(StandardCharsets.UTF_8);
            originalSha = digest(original);
            canonicalSha = digest(canonical);
            storedBody = segmented ? ByteBuffer.allocate(48).putLong(SEGMENT_MAGIC).putLong(canonical.length)
                    .put(canonicalSha).array() : canonical;
            storedSha = segmented ? digest(storedBody) : canonicalSha;
            identity = new JSONArray().put(id).put(JSONObject.NULL).put(revision)
                    .put(hex(storedSha)).put(hex(originalSha)).toString();
        }
    }

    private static final class Resource {
        final byte[] contents;
        final String sha;
        final Path target;

        Resource(Path input, Path folder) throws Exception {
            contents = Files.readAllBytes(input);
            require(contents.length > 0 && contents.length <= 1024 * 1024, "fixture resource size");
            sha = hex(digest(contents));
            target = folder.resolve(sha);
        }

        void validate() throws Exception {
            if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS) || Files.size(target) != contents.length
                    || !Arrays.equals(Files.readAllBytes(target), contents)) throw new Refused("REPAIR_REQUIRED");
        }

        void publish(Path folder, AtomicPromoteProbe port, boolean failSync) throws Exception {
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                validate();
                return;
            }
            Path staged = folder.resolve("stage-" + UUID.randomUUID());
            try {
                AtomicPromoteProbe.write(staged, contents, descriptor -> {
                    if (failSync) Os.fsync(new FileDescriptor());
                    else descriptor.sync();
                });
                require(Arrays.equals(Files.readAllBytes(staged), contents), "closed stage bytes");
                int errno = port.promote(staged, target);
                if (errno != 0 && errno != OsConstants.EEXIST) throw new IllegalStateException("publish errno " + errno);
                validate();
            } catch (IOException | ErrnoException failure) {
                throw new Refused("STAGING_FAILED", failure);
            } finally {
                Files.deleteIfExists(staged);
            }
        }
    }

    private void record(SQLiteDatabase db, Path folder, String operation, Checkpoint value) throws Exception {
        db.execSQL("INSERT INTO document VALUES(?,?,?)", new Object[]{value.id, value.revision, value.storedBody});
        if (segmented) {
            for (int start = 0, ordinal = 0; start < value.canonical.length; start += SEGMENT, ordinal++) {
                byte[] slice = Arrays.copyOfRange(value.canonical, start, Math.min(start + SEGMENT, value.canonical.length));
                db.execSQL("INSERT INTO checkpoint_segment VALUES(?,?,?)", new Object[]{value.id, ordinal, slice});
                if (ordinal == 0 && stage.equals("first-segment")) cut(folder, stage);
            }
        }
        db.execSQL("INSERT INTO legacy_source VALUES(?,?)", new Object[]{value.id, value.original});
        db.execSQL("INSERT INTO operation VALUES(?,?,NULL,?,?,?)",
                new Object[]{operation, value.id, value.revision, value.storedSha, value.originalSha});
    }

    private static boolean segmentedArchiveMatches(SQLiteDatabase db, Checkpoint value) throws Exception {
        String length = text(db, "SELECT length(original) FROM legacy_source WHERE document_id=? "
                + "AND typeof(original)='blob'", value.id);
        if (!Integer.toString(value.original.length).equals(length)) return false;
        MessageDigest hash = MessageDigest.getInstance("SHA-256");
        for (int offset = 0; offset < value.original.length; offset += SEGMENT) {
            int count = Math.min(SEGMENT, value.original.length - offset);
            byte[] part = blob(db, "SELECT substr(original," + (offset + 1) + "," + count
                    + ") FROM legacy_source WHERE document_id=?", value.id);
            if (part == null || part.length != count) return false;
            hash.update(part);
        }
        return MessageDigest.isEqual(value.originalSha, hash.digest());
    }

    private static boolean segmentsMatch(SQLiteDatabase db, Checkpoint value) throws Exception {
        MessageDigest hash = MessageDigest.getInstance("SHA-256");
        int parts = (value.canonical.length + SEGMENT - 1) / SEGMENT;
        for (int ordinal = 0; ordinal < parts; ordinal++) {
            int count = Math.min(SEGMENT, value.canonical.length - ordinal * SEGMENT);
            byte[] part = blob(db, "SELECT CASE WHEN typeof(payload)='blob' AND length(payload)=" + count
                    + " THEN payload END FROM checkpoint_segment WHERE document_id=? AND ordinal=" + ordinal, value.id);
            if (part == null || part.length != count) return false;
            hash.update(part);
        }
        return MessageDigest.isEqual(value.canonicalSha, hash.digest()) && Integer.toString(parts).equals(
                text(db, "SELECT count(*) FROM checkpoint_segment WHERE document_id=?", value.id));
    }

    private boolean replay(SQLiteDatabase db, Checkpoint value, List<Resource> resources) throws Exception {
        String id = text(db, "SELECT document_id FROM operation WHERE id=?", OP);
        if (id == null) return false;
        if (!value.id.equals(id)
                || !Long.toString(value.revision).equals(text(db, "SELECT revision FROM operation WHERE id=?", OP))
                || !Arrays.equals(blob(db, "SELECT checkpoint_sha256 FROM operation WHERE id=?", OP), value.storedSha)
                || !Arrays.equals(blob(db, "SELECT source_sha256 FROM operation WHERE id=?", OP), value.originalSha)
                || !manifestMatches(db, "operation_resource", resources))
            throw new Refused("OPERATION_CONFLICT");
        String bodyColumn = segmented ? "CASE WHEN typeof(checkpoint)='blob' AND length(checkpoint)=48 THEN checkpoint END"
                : "checkpoint";
        if (!Arrays.equals(blob(db, "SELECT " + bodyColumn + " FROM document WHERE id=?", id), value.storedBody))
            throw new Refused("REPAIR_REQUIRED");
        boolean matches = segmented ? (segmentsMatch(db, value) && segmentedArchiveMatches(db, value))
                : Arrays.equals(blob(db, "SELECT original FROM legacy_source WHERE document_id=?", id), value.original);
        if (!matches) throw new Refused("REPAIR_REQUIRED");
        for (Resource resource : resources) {
            if (!Integer.toString(resource.contents.length).equals(text(db, "SELECT size FROM resource WHERE sha256=?", resource.sha)))
                throw new Refused("REPAIR_REQUIRED");
            resource.validate();
        }
        return true;
    }

    private static boolean manifestMatches(SQLiteDatabase db, String table, List<Resource> resources) {
        try (Cursor cursor = db.rawQuery("SELECT sha256, "
                + (table.equals("import_task_resource") ? "size" : "NULL") + " FROM " + table + " WHERE operation_id=? ORDER BY sha256",
                new String[]{OP})) {
            for (Resource resource : resources) {
                if (!cursor.moveToNext() || !resource.sha.equals(cursor.getString(0))
                        || (table.equals("import_task_resource") && resource.contents.length != cursor.getLong(1)))
                    return false;
            }
            return !cursor.moveToNext();
        }
    }

    private static void cut(Path folder, String stage) throws Exception {
        cut(folder, stage, new JSONObject());
    }

    private static void cut(Path folder, String stage, JSONObject marker) throws Exception {
        marker.put("cut", stage).put("pid", Process.myPid()).put("domain", domain());
        AtomicPromoteProbe.write(folder.resolve(stage + ".json"), marker.toString().getBytes(StandardCharsets.UTF_8));
        Process.killProcess(Process.myPid());
        throw new AssertionError("SIGKILL returned");
    }

    private static String cancelState(SQLiteDatabase db) {
        return text(db, "SELECT cancel_state FROM import_task WHERE operation_id=?", OP);
    }

    private static boolean acknowledgeCancellation(SQLiteDatabase db) {
        String state = cancelState(db);
        if ("requested".equals(state)) {
            db.execSQL("UPDATE import_task SET cancel_state='cancelled' WHERE operation_id=?", new Object[]{OP});
            return true;
        }
        return "cancelled".equals(state);
    }

    private String requestCancellation(SQLiteDatabase db, Checkpoint value, List<Resource> resources,
                                              String attempt) throws Exception {
        db.beginTransactionNonExclusive();
        try {
            checkWriter(db);
            String status;
            if (replay(db, value, resources)) {
                status = "ALREADY_COMMITTED";
            } else {
                String identity = text(db, "SELECT identity FROM import_task WHERE operation_id=?", OP);
                require(value.identity.equals(identity) && manifestMatches(db, "import_task_resource", resources),
                        "cancel request identity");
                if (!attempt.equals(text(db, "SELECT active_attempt FROM import_task WHERE operation_id=?", OP))) {
                    status = "STALE_ATTEMPT";
                } else if ("cancelled".equals(cancelState(db))) {
                    status = "CANCELLED";
                } else {
                    db.execSQL("UPDATE import_task SET cancel_state='requested' WHERE operation_id=?", new Object[]{OP});
                    status = "CANCEL_REQUESTED";
                }
            }
            db.setTransactionSuccessful();
            return status;
        } finally { db.endTransaction(); }
    }

    private static SQLiteDatabase openWriter(Path path, int flags) {
        SQLiteDatabase db = SQLiteDatabase.openDatabase(path.toString(), null, flags, damaged -> {});
        try {
            db.setForeignKeyConstraintsEnabled(true);
            db.execSQL("PRAGMA synchronous=FULL");
            return db;
        } catch (RuntimeException | Error failure) {
            db.close();
            throw failure;
        }
    }

    private String importCheckpoint(SQLiteDatabase db, Path folder, Checkpoint value, List<Resource> resources)
            throws Exception {
        db.beginTransactionNonExclusive();
        try {
            checkWriter(db);
            if (replay(db, value, resources)) {
                db.setTransactionSuccessful();
                return "REPLAYED";
            }
            String pending = text(db, "SELECT identity FROM import_task WHERE operation_id=?", OP);
            if (pending == null) {
                require(text(db, "SELECT id FROM document WHERE id=?", value.id) == null, "fresh document");
                db.execSQL("INSERT INTO import_task(operation_id,document_id,identity) VALUES(?,?,?)",
                        new Object[]{OP, value.id, value.identity});
                for (Resource resource : resources)
                    db.execSQL("INSERT INTO import_task_resource VALUES(?,?,?)",
                            new Object[]{OP, resource.sha, resource.contents.length});
            } else if (!pending.equals(value.identity) || !manifestMatches(db, "import_task_resource", resources)) {
                throw new Refused("OPERATION_CONFLICT");
            }
            if (acknowledgeCancellation(db)) {
                db.setTransactionSuccessful();
                return "CANCELLED";
            }
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }

        AtomicPromoteProbe port = new AtomicPromoteProbe();
        for (Resource resource : resources) {
            resource.publish(folder, port, stage.equals("resource-file-sync-failure"));
            // Retry also synchronizes directories for a file published by a prior attempt.
            syncDirectory(resource.target.getParent());
            syncDirectory(folder);
            if (stage.equals("resource-published")) cut(folder, stage);
            if (stage.equals("cancel-live")) {
                // This second pool may request cancellation but the producer still owns the task.
                try (SQLiteDatabase client = openWriter(folder.resolve("checkpoint.sqlite"),
                        SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING)) {
                    require("CANCEL_REQUESTED".equals(requestCancellation(client, value, resources, "first")),
                            "live cancel request");
                    require("requested".equals(cancelState(client))
                            && manifestMatches(client, "import_task_resource", resources), "request keeps holds");
                }
                break;
            }
        }
        db.beginTransactionNonExclusive();
        try {
            checkWriter(db);
            if (replay(db, value, resources)) {
                db.setTransactionSuccessful();
                return "REPLAYED";
            }
            require(value.identity.equals(text(db, "SELECT identity FROM import_task WHERE operation_id=?", OP))
                    && manifestMatches(db, "import_task_resource", resources), "pending ownership");
            if (acknowledgeCancellation(db)) {
                db.setTransactionSuccessful();
                return "CANCELLED";
            }
            record(db, folder, OP, value);
            for (Resource resource : resources) {
                resource.validate();
                db.execSQL("INSERT OR IGNORE INTO resource VALUES(?,?)",
                        new Object[]{resource.sha, resource.contents.length});
                require(Integer.toString(resource.contents.length).equals(text(db, "SELECT size FROM resource WHERE sha256=?", resource.sha)),
                        "resource size");
                db.execSQL("INSERT INTO operation_resource VALUES(?,?)", new Object[]{OP, resource.sha});
            }
            db.execSQL("DELETE FROM import_task WHERE operation_id=?", new Object[]{OP});
            if (stage.equals("before-commit")) cut(folder, stage);
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
        if (stage.equals("after-commit")) cut(folder, stage);
        return "COMMITTED";
    }

    private void syncDirectory(Path directory) throws Refused {
        try {
            FileDescriptor fd = Os.open(directory.toString(),
                    OsConstants.O_RDONLY | OsConstants.O_CLOEXEC, 0);
            try {
                if (!OsConstants.S_ISDIR(Os.fstat(fd).st_mode))
                    throw new ErrnoException("directory type check", OsConstants.ENOTDIR);
                Os.fsync(fd);
            } finally {
                Os.close(fd);
            }
        } catch (ErrnoException failure) {
            directorySyncErrno = failure.errno;
            throw new Refused("DIRECTORY_SYNC_FAILED");
        }
    }

    private static String attachmentIdentity(Path file, Resource resource) throws Exception {
        if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) return null;
        StructStat metadata = Os.lstat(file.toString());
        if (!OsConstants.S_ISREG(metadata.st_mode) || metadata.st_size != resource.contents.length
                || !Arrays.equals(Files.readAllBytes(file), resource.contents)) throw new Refused("REPAIR_REQUIRED");
        return metadata.st_dev + ":" + metadata.st_ino;
    }

    private String retire(SQLiteDatabase db, Path folder, Resource resource) throws Exception {
        Path source = resource.target;
        Path tombstone = folder.resolve("retire-tombstone");
        db.beginTransactionNonExclusive();
        try {
            checkWriter(db);
            if (text(db, "SELECT state FROM retirement WHERE sha256=?", resource.sha) == null) {
                boolean protectedResource = text(db, "SELECT 1 FROM resource WHERE sha256=?", resource.sha) != null
                        || text(db, "SELECT 1 FROM retirement_reader WHERE sha256=?", resource.sha) != null
                        || text(db, "SELECT 1 FROM import_task_resource r JOIN import_task t USING (operation_id)"
                                + " WHERE r.sha256=? AND t.cancel_state<>'cancelled'", resource.sha) != null;
                if (protectedResource) return "PROTECTED";
                String identity = attachmentIdentity(source, resource);
                if (identity == null || Files.exists(tombstone, LinkOption.NOFOLLOW_LINKS))
                    throw new Refused("REPAIR_REQUIRED");
                db.execSQL("INSERT INTO retirement VALUES(?,'retiring',?)", new Object[]{resource.sha, identity});
            }
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
        if (stage.equals("retire-reserved")) cut(folder, stage);

        db.beginTransactionNonExclusive();
        try {
            checkWriter(db);
            if ("retiring".equals(text(db, "SELECT state FROM retirement WHERE sha256=?", resource.sha))) {
                String expected = text(db, "SELECT identity FROM retirement WHERE sha256=?", resource.sha);
                String original = attachmentIdentity(source, resource);
                String moved = attachmentIdentity(tombstone, resource);
                if (expected.equals(original) && moved == null) {
                    int errno = new AtomicPromoteProbe().promote(source, tombstone);
                    if (errno == OsConstants.EEXIST) throw new Refused("REPAIR_REQUIRED");
                    require(errno == 0, "retirement rename errno " + errno);
                    if (stage.equals("retire-moved")) cut(folder, stage);
                    original = attachmentIdentity(source, resource);
                    moved = attachmentIdentity(tombstone, resource);
                }
                if (original != null || !expected.equals(moved)) throw new Refused("REPAIR_REQUIRED");
                syncDirectory(source.getParent());
                syncDirectory(stage.equals("retire-move-sync-failure") ? tombstone.resolve("sync-control") : folder);
                db.execSQL("UPDATE retirement SET state='delete-pending' WHERE sha256=?", new Object[]{resource.sha});
            }
            db.setTransactionSuccessful();
        } finally { db.endTransaction(); }
        if (stage.equals("retire-delete-pending")) cut(folder, stage);

        db.beginTransactionNonExclusive();
        try {
            checkWriter(db);
            if (Files.exists(source, LinkOption.NOFOLLOW_LINKS)) throw new Refused("REPAIR_REQUIRED");
            String current = text(db, "SELECT state FROM retirement WHERE sha256=?", resource.sha);
            String moved = attachmentIdentity(tombstone, resource);
            if ("retired".equals(current)) {
                if (moved != null) throw new Refused("REPAIR_REQUIRED");
                return "RETIRED";
            }
            require("delete-pending".equals(current), "invalid retirement state");
            if (moved != null) {
                String expected = text(db, "SELECT identity FROM retirement WHERE sha256=?", resource.sha);
                if (!expected.equals(moved)) throw new Refused("REPAIR_REQUIRED");
                Files.delete(tombstone);
                if (stage.equals("retire-unlinked")) cut(folder, stage);
            }
            // Even if the tombstone is already absent, sync the directory before acknowledging removal.
            syncDirectory(stage.equals("retire-unlink-sync-failure") ? folder.resolve("legacy.ncp").resolve("sync-control") : folder);
            db.execSQL("UPDATE retirement SET state='retired' WHERE sha256=?", new Object[]{resource.sha});
            db.setTransactionSuccessful();
            return "RETIRED";
        } finally { db.endTransaction(); }
    }

    private String retirementStep(SQLiteDatabase db, Path folder, Resource resource) throws Exception {
        if (stage.equals("retire-pin") || stage.equals("retire-release") || stage.equals("retire-stale-release")) {
            db.beginTransactionNonExclusive();
            try {
                checkWriter(db);
                if (stage.equals("retire-pin")) {
                    if (text(db, "SELECT 1 FROM retirement WHERE sha256=?", resource.sha) != null)
                        return "RESOURCE_NOT_AVAILABLE";
                    if (attachmentIdentity(resource.target, resource) == null) throw new Refused("REPAIR_REQUIRED");
                    db.execSQL("INSERT INTO retirement_reader VALUES(?,'reader-new')", new Object[]{resource.sha});
                } else {
                    String owner = stage.equals("retire-release") ? "reader-new" : "reader-old";
                    int changed = db.delete("retirement_reader", "sha256=? AND owner=?", new String[]{resource.sha, owner});
                    db.setTransactionSuccessful();
                    return changed == 1 ? "RELEASED" : "STALE_READER";
                }
                db.setTransactionSuccessful();
            } finally { db.endTransaction(); }
            try (InputStream reader = Files.newInputStream(resource.target);
                 SQLiteDatabase collector = openWriter(folder.resolve("checkpoint.sqlite"),
                         SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING)) {
                require("PROTECTED".equals(retire(collector, folder, resource)), "live reader must protect file");
                for (byte expected : resource.contents)
                    require(reader.read() == (expected & 255), "pinned reader bytes");
                require(reader.read() == -1, "pinned reader length");
            }
            // The later process releases the durable pin, modeling a lost release receipt.
            return "PINNED";
        }
        return retire(db, folder, resource);
    }

    private static String identity(StructStat metadata) {
        return metadata.st_dev + ":" + metadata.st_ino;
    }

    private static FileDescriptor openReaderLock(Path folder) throws Refused {
        try {
            return Os.open(folder.resolve(READER_LOCK).toString(),
                    OsConstants.O_RDWR | OsConstants.O_CLOEXEC | OsConstants.O_NOFOLLOW | OsConstants.O_NONBLOCK, 0);
        } catch (ErrnoException error) {
            throw new Refused("LOCK_IDENTITY_UNKNOWN");
        }
    }

    private static void validateReaderLock(SQLiteDatabase db, Path folder, FileDescriptor fd) throws Exception {
        StructStat opened = Os.fstat(fd);
        StructStat named = Os.lstat(folder.resolve(READER_LOCK).toString());
        if (!OsConstants.S_ISREG(opened.st_mode) || !identity(opened).equals(identity(named))
                || !identity(opened).equals(text(db, "SELECT identity FROM retirement_reader_scope")))
            throw new Refused("LOCK_IDENTITY_UNKNOWN");
    }

    private static String recoverPins(SQLiteDatabase db, Path folder) throws Exception {
        try {
            FileDescriptor fd = openReaderLock(folder);
            try {
                validateReaderLock(db, folder, fd);
                try (FileOutputStream stream = new FileOutputStream(fd);
                     FileLock guard = stream.getChannel().tryLock()) {
                    if (guard == null) return "OWNER_BUSY";
                    validateReaderLock(db, folder, fd);
                    db.beginTransactionNonExclusive();
                    try {
                        checkWriter(db);
                        int removed = db.delete("retirement_reader", "substr(owner,1,?)=?",
                                new String[]{Integer.toString(READER_PREFIX.length()), READER_PREFIX});
                        db.setTransactionSuccessful();
                        return "RECOVERED_" + removed;
                    } finally { db.endTransaction(); }
                }
            } finally { if (fd.valid()) Os.close(fd); }
        } catch (Refused refusal) {
            return refusal.status;
        }
    }

    private static Path fixtureFolder(android.content.Context context, String scope) {
        require(scope != null && scope.matches("dev041-joint-[0-9a-f-]{36}"), "isolated fixture");
        Path folder = context.getCacheDir().toPath().resolve(scope);
        require(Files.isDirectory(folder, LinkOption.NOFOLLOW_LINKS), "fixture directory");
        return folder;
    }

    public static final class ReaderRecoveryProvider extends ContentProvider {
        @Override public boolean onCreate() { return true; }
        @Override public Bundle call(String method, String scope, Bundle extras) {
            require("recover".equals(method), "unknown fixture method");
            Path folder = fixtureFolder(getContext(), scope);
            try (SQLiteDatabase db = openWriter(folder.resolve("checkpoint.sqlite"), SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING)) {
                Bundle event = new Bundle();
                event.putString("status", recoverPins(db, folder));
                event.putInt("pid", Process.myPid());
                event.putString("domain", domain());
                return event;
            } catch (Exception error) {
                throw new IllegalStateException("Reader recovery probe failed", error);
            }
        }
        @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String order) {
            throw new UnsupportedOperationException();
        }
        @Override public String getType(Uri uri) { throw new UnsupportedOperationException(); }
        @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
        @Override public int delete(Uri uri, String selection, String[] args) { throw new UnsupportedOperationException(); }
        @Override public int update(Uri uri, ContentValues values, String selection, String[] args) {
            throw new UnsupportedOperationException();
        }
    }

    private JSONObject checkRival(String expected) throws Exception {
        Uri endpoint = Uri.parse("content://" + getTargetContext().getPackageName() + ".reader-recovery");
        Bundle reply = getTargetContext().getContentResolver().call(endpoint, "recover", scope, null);
        require(reply != null && expected.equals(reply.getString("status")) && reply.getInt("pid") != Process.myPid(),
                "Independent reader recovery " + expected);
        return new JSONObject().put("status", reply.getString("status"))
                .put("pid", reply.getInt("pid")).put("domain", reply.getString("domain"));
    }

    private void crashPinnedReader(SQLiteDatabase db, Path folder, Resource resource) throws Exception {
        FileDescriptor fd = openReaderLock(folder);
        try (FileOutputStream stream = new FileOutputStream(fd); FileLock guard = stream.getChannel().tryLock()) {
            require(guard != null, "Unexpected active reader coordinator");
            validateReaderLock(db, folder, fd);
            String owner = READER_PREFIX + UUID.randomUUID();
            db.beginTransactionNonExclusive();
            try {
                checkWriter(db);
                require(text(db, "SELECT 1 FROM retirement WHERE sha256=?", resource.sha) == null
                        && attachmentIdentity(resource.target, resource) != null, "Reader cannot open resource");
                db.execSQL("INSERT INTO retirement_reader VALUES(?,?)", new Object[]{resource.sha, owner});
                db.setTransactionSuccessful();
            } finally { db.endTransaction(); }
            try (InputStream asset = Files.newInputStream(resource.target)) {
                for (byte value : resource.contents) require(asset.read() == (value & 255), "Reader resource bytes");
                require(asset.read() == -1, "Reader resource length");
                JSONObject busy = checkRival("OWNER_BUSY");
                Path lock = folder.resolve(READER_LOCK);
                Path saved = folder.resolve("fixture-original-owner.lock");
                Files.move(lock, saved);
                JSONObject replaced;
                try {
                    Files.createFile(lock);
                    replaced = checkRival("LOCK_IDENTITY_UNKNOWN");
                } finally {
                    Files.deleteIfExists(lock);
                    Files.move(saved, lock);
                }
                validateReaderLock(db, folder, fd);
                cut(folder, stage, new JSONObject().put("owner", owner).put("resource_sha256", resource.sha)
                        .put("busy", busy).put("replaced", replaced));
            }
        } finally { if (fd.valid()) Os.close(fd); }
    }

    private static String domain() throws Exception {
        return new String(Files.readAllBytes(Paths.get("/proc/self/attr/current")), StandardCharsets.UTF_8).trim();
    }

    @Override public void onCreate(Bundle args) {
        super.onCreate(args);
        scope = args.getString("scope");
        stage = args.getString("stage");
        segmented = "true".equals(args.getString("segmented"));
        start();
    }

    @Override public void onStart() {
        Bundle output = new Bundle();
        try {
            Path folder = fixtureFolder(getTargetContext(), scope);
            require(stage.matches("init|resource-published|resource-file-sync-failure|first-segment|archive-alias|archive-corrupt|before-commit|after-commit|replay|conflict|cancel-request|cancel-stale|cancel-live"
                    + "|retire|retire-(pin|release|stale-release|reserved|moved|delete-pending|unlinked|move-sync-failure|unlink-sync-failure)"
                    + "|reader-(cut|recover)"), "stage");
            Path path = folder.resolve("checkpoint.sqlite");
            boolean initial = stage.equals("init");
            require(Files.exists(path) != initial, "fixture database lifecycle");
            int flags = SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING | (initial ? SQLiteDatabase.CREATE_IF_NECESSARY : 0);
            String status, sqlite;
            Integer stageSyncErrno = null;
            try (SQLiteDatabase db = openWriter(path, flags)) {
                if (initial) {
                    Path lock = Files.createFile(folder.resolve(READER_LOCK));
                    JSONArray statements = new JSONArray(new String(Files.readAllBytes(folder.resolve("schema.json")),
                            StandardCharsets.UTF_8));
                    Checkpoint existing = new Checkpoint(folder.resolve("existing.ncp"), segmented);
                    db.beginTransactionNonExclusive();
                    try {
                        checkWriter(db);
                        for (int index = 0; index < statements.length(); index++) db.execSQL(statements.getString(index));
                        db.execSQL("ALTER TABLE import_task ADD COLUMN active_attempt TEXT NOT NULL DEFAULT 'first'");
                        db.execSQL("ALTER TABLE import_task ADD COLUMN cancel_state TEXT NOT NULL DEFAULT 'active'");
                        db.execSQL("CREATE TABLE retirement(sha256 TEXT PRIMARY KEY, state TEXT NOT NULL, identity TEXT NOT NULL)");
                        db.execSQL("CREATE TABLE retirement_reader(sha256 TEXT, owner TEXT, PRIMARY KEY(sha256,owner))");
                        db.execSQL("CREATE TABLE retirement_reader_scope(identity TEXT NOT NULL)");
                        db.execSQL("INSERT INTO retirement_reader_scope VALUES(?)",
                                new Object[]{identity(Os.lstat(lock.toString()))});
                        db.setVersion(segmented ? 3 : 2);
                        record(db, folder, "existing", existing);
                        db.setTransactionSuccessful();
                    } finally { db.endTransaction(); }
                    status = "SEEDED";
                } else {
                    require(db.getVersion() == (segmented ? 3 : 2), "schema version");
                    Checkpoint value = new Checkpoint(folder.resolve(
                            stage.equals("archive-alias") ? "legacy-alias.ncp" : "legacy.ncp"), segmented);
                    Path targets = Files.createDirectories(folder.resolve("resources"));
                    List<Resource> resources = new ArrayList<>();
                    resources.add(new Resource(folder.resolve("resource-a.bin"), targets));
                    if (!stage.equals("conflict")) resources.add(new Resource(folder.resolve("resource-b.bin"), targets));
                    resources.sort(Comparator.comparing(resource -> resource.sha));
                    try {
                        if (stage.equals("archive-corrupt")) {
                            require(segmented, "segmented fixture only");
                            db.execSQL("UPDATE legacy_source SET original=zeroblob(length(original)) WHERE document_id=?",
                                    new Object[]{value.id});
                            status = "ARCHIVE_DAMAGED";
                        } else if (stage.startsWith("retire")) {
                            status = retirementStep(db, folder, resources.get(0));
                        } else if (stage.equals("reader-cut")) {
                            crashPinnedReader(db, folder, resources.get(0));
                            throw new AssertionError("Reader was not killed");
                        } else if (stage.equals("reader-recover")) {
                            status = recoverPins(db, folder);
                        } else if (stage.equals("cancel-request") || stage.equals("cancel-stale")) {
                            status = requestCancellation(db, value, resources, stage.equals("cancel-stale") ? "stale" : "first");
                        } else {
                            status = importCheckpoint(db, folder, value, resources);
                        }
                    } catch (Refused refusal) {
                        status = refusal.status;
                        if (status.equals("STAGING_FAILED") && refusal.getCause() instanceof ErrnoException)
                            stageSyncErrno = ((ErrnoException) refusal.getCause()).errno;
                    }
                }
                sqlite = text(db, "SELECT sqlite_version()");
            }
            output.putString("joint", new JSONObject().put("status", status).put("stage", stage)
                    .put("pid", Process.myPid()).put("sqlite", sqlite).put("domain", domain())
                    .put("directory_sync_errno", directorySyncErrno).put("stage_sync_errno", stageSyncErrno).toString());
            finish(Activity.RESULT_OK, output);
        } catch (Exception | AssertionError failure) {
            output.putString("failure", android.util.Log.getStackTraceString(failure));
            finish(Activity.RESULT_CANCELED, output);
        }
    }
}
