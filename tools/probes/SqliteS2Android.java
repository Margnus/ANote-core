package dev.notecore.probes;

import android.database.Cursor;
import android.database.DatabaseUtils;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteDatabaseLockedException;
import android.os.Process;

import java.io.BufferedReader;
import java.io.DataInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.Map;
import java.util.TreeMap;
import java.util.Locale;
import java.util.StringJoiner;
import java.util.concurrent.TimeUnit;

public final class SqliteS2Android {
    private static final String DOCUMENT = "s2-mixed-budget";
    private static final int SEGMENT = 256 * 1024;
    private static final long MAX_RESOURCE = 1024 * 1024;
    private static final long MAX_BODY = 40L * 1024 * 1024;
    private static final long MAGIC = 0x53324348554e3100L;

    private static final class ReplayConflict extends Exception {}
    private static final class RepairRequired extends IOException {
        RepairRequired() {}
        RepairRequired(IOException cause) { super(cause); }
    }

    private static final class InvalidSegment extends IllegalStateException {
        final int ordinal;

        InvalidSegment(int ordinal) {
            super("Invalid segment " + ordinal);
            this.ordinal = ordinal;
        }
    }

    @FunctionalInterface
    private interface ReadSegment {
        void accept(int ordinal, byte[] payload) throws Exception;
    }

    private static void require(boolean condition, String problem) {
        if (!condition) throw new IllegalStateException(problem);
    }

    private static MessageDigest sha() throws Exception {
        return MessageDigest.getInstance("SHA-256");
    }

    private static String hex(byte[] bytes) {
        StringBuilder result = new StringBuilder();
        for (byte value : bytes) result.append(String.format(Locale.ROOT, "%02x", value & 255));
        return result.toString();
    }

    private static long count(SQLiteDatabase db, String sql, String... args) {
        return DatabaseUtils.longForQuery(db, sql, args);
    }

    private static Map<String, Long> resources(File folder) throws Exception {
        Map<String, Long> result = new TreeMap<>();
        for (File file : new File(folder, "resources").listFiles()) {
            result.put(file.getName(), file.length());
        }
        require(result.size() == 16, "Incomplete resource fixture");
        verifyResourceFiles(folder, result);
        return result;
    }

    private static void verifyResourceFiles(File folder, Map<String, Long> manifest) throws Exception {
        for (Map.Entry<String, Long> entry : manifest.entrySet()) {
            String key = entry.getKey();
            Long size = entry.getValue();
            if (!key.matches("[0-9a-f]{64}") || size == null || size <= 0 || size > MAX_RESOURCE) {
                throw new RepairRequired();
            }
            File file = new File(new File(folder, "resources"), key);
            if (!Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) || file.length() != size) {
                throw new RepairRequired();
            }
            byte[] bytes = new byte[size.intValue()];
            try (DataInputStream source = new DataInputStream(new FileInputStream(file))) {
                source.readFully(bytes);
                if (source.read() != -1) throw new IOException("Resource size changed");
            } catch (IOException failure) {
                throw new RepairRequired(failure);
            }
            if (!key.equals(hex(sha().digest(bytes)))) throw new RepairRequired();
        }
    }

    private static byte[] verifyHead(SQLiteDatabase db, int revision, Map<String, Long> resources)
            throws Exception {
        return verifyHead(db, revision, resources, (ordinal, payload) -> {});
    }

    private static boolean operationMatches(SQLiteDatabase db, int revision, byte[] descriptor) throws Exception {
        try (Cursor receipt = db.rawQuery(
                "SELECT document_id,base_revision,revision,hex(checkpoint_sha256),source_sha256 "
                + "FROM operation WHERE id=?", new String[]{"s2-" + revision})) {
            return receipt.moveToFirst() && DOCUMENT.equals(receipt.getString(0))
                    && (revision == 1 ? receipt.isNull(1) : receipt.getInt(1) == revision - 1)
                    && receipt.getInt(2) == revision && receipt.isNull(4)
                    && hex(sha().digest(descriptor)).equalsIgnoreCase(receipt.getString(3));
        }
    }

    private static byte[] manifestDigest(Map<String, Long> manifest) throws Exception {
        StringJoiner encoded = new StringJoiner(",", "[", "]");
        for (Map.Entry<String, Long> entry : new TreeMap<>(manifest).entrySet()) {
            String key = entry.getKey();
            Long size = entry.getValue();
            if (!key.matches("[0-9a-f]{64}") || size == null || size <= 0 || size > MAX_RESOURCE) {
                throw new RepairRequired();
            }
            encoded.add("[\"" + key + "\"," + size + "]");
        }
        return sha().digest(encoded.toString().getBytes(StandardCharsets.US_ASCII));
    }

    private static Map<String, Long> recordedReferences(SQLiteDatabase db, int revision) throws Exception {
        Map<String, Long> actual = new TreeMap<>();
        try (Cursor refs = db.rawQuery(
                "SELECT operation_resource.sha256,resource.size FROM operation_resource "
                + "LEFT JOIN resource ON resource.sha256=operation_resource.sha256 WHERE operation_id=?",
                new String[]{"s2-" + revision})) {
            while (refs.moveToNext()) actual.put(refs.getString(0), refs.isNull(1) ? null : refs.getLong(1));
        }
        try (Cursor stored = db.rawQuery("SELECT sha256 FROM operation_manifest WHERE operation_id=?",
                new String[]{"s2-" + revision})) {
            if (!stored.moveToFirst() || !MessageDigest.isEqual(manifestDigest(actual), stored.getBlob(0))) {
                throw new RepairRequired();
            }
        }
        return actual;
    }

    private static byte[] verifyRecordedHead(SQLiteDatabase db, File folder, int revision) throws Exception {
        byte[] checksum = verifyHeadBody(db, revision, (ordinal, payload) -> {});
        verifyResourceFiles(folder, recordedReferences(db, revision));
        return checksum;
    }

    private static byte[] verifyHead(SQLiteDatabase db, int revision, Map<String, Long> resources,
                                     ReadSegment readSegment) throws Exception {
        byte[] checksum = verifyHeadBody(db, revision, readSegment);
        require(recordedReferences(db, revision).equals(resources), "Wrong receipt resource references");
        return checksum;
    }

    private static byte[] verifyHeadBody(SQLiteDatabase db, int revision, ReadSegment readSegment) throws Exception {
        byte[] descriptor;
        try (Cursor head = db.rawQuery(
                "SELECT revision, CASE WHEN typeof(checkpoint)='blob' AND length(checkpoint)=48 "
                + "THEN checkpoint END FROM document WHERE id=?", new String[]{DOCUMENT})) {
            require(head.moveToFirst() && head.getInt(0) == revision && !head.isNull(1), "Wrong head");
            descriptor = head.getBlob(1);
        }
        require(operationMatches(db, revision, descriptor), "Wrong operation receipt");
        ByteBuffer metadata = ByteBuffer.wrap(descriptor);
        require(metadata.getLong() == MAGIC, "Wrong descriptor magic");
        long size = metadata.getLong();
        require(size > 0 && size <= MAX_BODY, "Wrong body size");
        byte[] expected = new byte[32];
        metadata.get(expected);
        require(count(db, "SELECT count(*) FROM checkpoint_segment WHERE document_id=?", DOCUMENT)
                == (size + SEGMENT - 1) / SEGMENT, "Wrong segment count");
        MessageDigest body = sha();
        for (int index = 0; (long) index * SEGMENT < size; index++) {
            byte[] payload;
            try (Cursor part = db.rawQuery(
                    "SELECT CASE WHEN typeof(payload)='blob' AND length(payload)<=262144 THEN payload END "
                    + "FROM checkpoint_segment WHERE document_id=? AND ordinal=?",
                    new String[]{DOCUMENT, Integer.toString(index)})) {
                if (!part.moveToFirst() || part.isNull(0)) throw new InvalidSegment(index);
                payload = part.getBlob(0);
                require(payload.length == Math.min(SEGMENT, size - (long) index * SEGMENT),
                        "Wrong segment length " + index);
            }
            body.update(payload);
            readSegment.accept(index, payload);
        }
        require(MessageDigest.isEqual(expected, body.digest()), "Body digest mismatch");
        return expected;
    }

    private static void cut(String requested, String phase) {
        if (requested.equals(phase)) {
            System.out.println("CUT " + phase);
            System.out.flush();
            Process.killProcess(Process.myPid());
            throw new AssertionError("Process termination returned");
        }
    }

    private static boolean write(SQLiteDatabase db, File folder, String[] args) throws Exception {
        return write(db, folder, args, resources(folder));
    }

    private static boolean write(SQLiteDatabase db, File folder, String[] args, Map<String, Long> resources)
            throws Exception {
        int revision = Integer.parseInt(args[2]);
        String operation = "s2-" + revision;
        String expected = args[3];
        String phase = args[4];
        File payload = new File(folder, revision == 1 ? "s2-before.bin" : "s2-after.bin");
        long size = payload.length();
        require(size > 0 && size <= MAX_BODY, "Invalid input size");
        require(expected.length() == 64, "Invalid input body digest");
        byte[] expectedBytes = new byte[32];
        for (int i = 0; i < expectedBytes.length; i++) {
            expectedBytes[i] = (byte) Integer.parseInt(expected.substring(2 * i, 2 * i + 2), 16);
        }
        byte[] descriptor = ByteBuffer.allocate(48).putLong(MAGIC).putLong(size).put(expectedBytes).array();
        db.beginTransaction();
        try {
            require(count(db, "PRAGMA synchronous") == 2, "Write connection requires synchronous=FULL");
            require("wal".equals(DatabaseUtils.stringForQuery(db, "PRAGMA journal_mode", null)),
                    "Write connection requires WAL");
            if (count(db, "SELECT count(*) FROM operation WHERE id=?", operation) == 1) {
                if (!operationMatches(db, revision, descriptor)) throw new ReplayConflict();
                if (!recordedReferences(db, revision).equals(resources)) throw new ReplayConflict();
                verifyResourceFiles(folder, resources);
                int current = Math.toIntExact(count(db, "SELECT revision FROM document WHERE id=?", DOCUMENT));
                require(current >= revision, "Head predates replayed operation");
                if (current == revision) verifyHeadBody(db, current, (ordinal, part) -> {});
                else verifyRecordedHead(db, folder, current);
                return false;
            }
            if (revision == 1) {
                require(count(db, "SELECT count(*) FROM document") == 0, "Unexpected base");
            } else {
                require(args[5].equals(hex(verifyRecordedHead(db, folder, revision - 1))), "Base digest conflict");
            }
            verifyResourceFiles(folder, resources);
            MessageDigest sha = sha();
            if (revision == 1) {
                db.execSQL("INSERT INTO document VALUES(?,?,?)", new Object[]{DOCUMENT, revision, descriptor});
            } else {
                db.execSQL("UPDATE document SET revision=?,checkpoint=? WHERE id=?",
                        new Object[]{revision, descriptor, DOCUMENT});
            }
            db.execSQL("DELETE FROM checkpoint_segment WHERE document_id=?", new Object[]{DOCUMENT});
            try (DataInputStream source = new DataInputStream(new FileInputStream(payload))) {
                for (int index = 0; (long) index * SEGMENT < size; index++) {
                    byte[] part = new byte[(int) Math.min(SEGMENT, size - (long) index * SEGMENT)];
                    source.readFully(part);
                    sha.update(part);
                    db.execSQL("INSERT INTO checkpoint_segment VALUES(?,?,?)",
                            new Object[]{DOCUMENT, index, part});
                    if (index == 0) cut(phase, "first-segment");
                }
                require(source.read() == -1 && MessageDigest.isEqual(expectedBytes, sha.digest()),
                        "Input body digest mismatch");
            }
            db.execSQL("INSERT INTO operation VALUES(?,?,?,?,?,NULL)",
                    new Object[]{operation, DOCUMENT, revision == 1 ? null : revision - 1,
                            revision, sha().digest(descriptor)});
            db.execSQL("INSERT INTO operation_manifest VALUES(?,?)", new Object[]{operation, manifestDigest(resources)});
            for (Map.Entry<String, Long> entry : resources.entrySet()) {
                db.execSQL("INSERT OR IGNORE INTO resource VALUES(?,?)",
                        new Object[]{entry.getKey(), entry.getValue()});
                require(count(db, "SELECT size FROM resource WHERE sha256=?", entry.getKey()) == entry.getValue(),
                        "Resource size mismatch");
                db.execSQL("INSERT INTO operation_resource VALUES(?,?)", new Object[]{operation, entry.getKey()});
            }
            cut(phase, "before-commit");
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
        cut(phase, "after-commit");
        return true;
    }

    private static SQLiteDatabase openFixture(File file) {
        SQLiteDatabase db = SQLiteDatabase.openOrCreateDatabase(file, null);
        try {
            db.setForeignKeyConstraintsEnabled(true);
            require(db.enableWriteAheadLogging(), "WAL unavailable");
            db.execSQL("PRAGMA synchronous=FULL");
            return db;
        } catch (RuntimeException | Error failure) {
            db.close();
            throw failure;
        }
    }

    private static void verifyHistoricalResources(File folder, String schema) throws Exception {
        File root = new File(folder, "historical-resources");
        File originals = new File(root, "resources");
        require(originals.mkdirs(), "Could not create isolated resource fixture");
        byte[] oldBody = "checkpoint with first revision image".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] newBody = "checkpoint with replacement image".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] oldAsset = "first revision image".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        byte[] newAsset = "replacement image in revision two".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String oldHash = hex(sha().digest(oldBody));
        String newHash = hex(sha().digest(newBody));
        String oldKey = hex(sha().digest(oldAsset));
        String newKey = hex(sha().digest(newAsset));
        Path currentAsset = new File(originals, newKey).toPath();
        Files.write(new File(root, "s2-before.bin").toPath(), oldBody);
        Files.write(new File(root, "s2-after.bin").toPath(), newBody);
        Files.write(new File(originals, oldKey).toPath(), oldAsset);
        Files.write(currentAsset, newAsset);
        Map<String, Long> oldRefs = java.util.Collections.singletonMap(oldKey, (long) oldAsset.length);
        Map<String, Long> newRefs = java.util.Collections.singletonMap(newKey, (long) newAsset.length);
        String[] first = {root.getPath(), "write", "1", oldHash, "none", oldHash};
        String[] next = {root.getPath(), "write", "2", newHash, "none", oldHash};
        File database = new File(root, "s2.sqlite");
        try (SQLiteDatabase db = openFixture(database)) {
            for (String sql : schema.split(";")) db.execSQL(sql);
            require(write(db, root, first, oldRefs), "Old revision did not commit");
            require(write(db, root, next, newRefs), "Replacement revision did not commit");
        }
        try (SQLiteDatabase db = openFixture(database)) {
            require(!write(db, root, first, oldRefs), "Valid historical replay did not return its receipt");
            try {
                write(db, root, first, newRefs);
                throw new AssertionError("Historical replay accepted a different manifest");
            } catch (ReplayConflict expected) {
                // The new resource is valid, so this is an identity conflict.
            }
            byte[] damaged = new byte[newAsset.length];
            Files.write(currentAsset, damaged);
            try {
                write(db, root, first, oldRefs);
                throw new AssertionError("Historical replay accepted a damaged current resource");
            } catch (RepairRequired expected) {
                require(java.util.Arrays.equals(Files.readAllBytes(currentAsset), damaged), "Damage was overwritten");
            }
            require(newHash.equals(hex(verifyHead(db, 2, newRefs))), "Current body changed on rejection");
            require(recordedReferences(db, 1).equals(oldRefs), "Historical manifest changed");
            require(count(db, "SELECT count(*) FROM operation") == 2, "Operation ledger changed");
            require(count(db, "SELECT count(*) FROM operation_resource") == 2, "Reference ledger changed");
            Files.write(currentAsset, newAsset);
            for (boolean substitute : new boolean[]{false, true}) {
                db.execSQL("DELETE FROM operation_resource WHERE operation_id='s2-2'");
                if (substitute) db.execSQL("INSERT INTO operation_resource VALUES('s2-2',?)", new Object[]{oldKey});
                try {
                    write(db, root, first, oldRefs);
                    throw new AssertionError("Historical replay accepted a changed current reference ledger");
                } catch (RepairRequired expected) {
                    require(count(db, "SELECT count(*) FROM operation_resource WHERE operation_id='s2-2'") ==
                            (substitute ? 1 : 0), "Damaged reference ledger changed on rejection");
                    require(newHash.equals(hex(verifyHeadBody(db, 2, (ordinal, part) -> {}))),
                            "Current body changed on reference rejection");
                }
            }
            db.execSQL("UPDATE operation_resource SET sha256=? WHERE operation_id='s2-2'", new Object[]{newKey});
            require(!write(db, root, first, oldRefs), "Repair did not restore historical replay");
            require(newHash.equals(hex(verifyRecordedHead(db, root, 2))), "Historical replay rewound the head");
        }
        System.out.println("HISTORICAL_RESOURCES REPLAYED OPERATION_CONFLICT REPAIR_REQUIRED REPAIR_REQUIRED "
                + "REPAIR_REQUIRED REPLAYED 2 2 2 " + newHash + " " + hex(manifestDigest(newRefs)));
    }

    private static void verifyOverlap(File folder, String schema, String before, String after) throws Exception {
        File file = new File(folder, "s2-overlap.sqlite");
        String[] first = {folder.getPath(), "write", "1", before, "none", before};
        String[] next = {folder.getPath(), "write", "2", after, "none", before};
        Map<String, Long> refs = resources(folder);
        try (SQLiteDatabase writer = openFixture(file)) {
            for (String sql : schema.split(";")) writer.execSQL(sql);
            require(write(writer, folder, first), "Could not seed revision 1");
            try (SQLiteDatabase reader = openFixture(file)) {
                reader.beginTransactionNonExclusive();
                try {
                    String old = hex(verifyHead(reader, 1, refs, (ordinal, payload) -> {
                        if (ordinal != 0) return;
                        try {
                            write(writer, folder, next);
                        } catch (SQLiteDatabaseLockedException expected) {
                            return;
                        }
                        throw new AssertionError("Writer acquired a transaction during the API 26 reader");
                    }));
                    require(before.equals(old), "Serialized reader changed revisions");
                } finally {
                    reader.endTransaction();
                }
                require(count(writer, "SELECT count(*) FROM operation") == 1, "Locked writer left a receipt");

                // Deliberately remove the transaction as a negative control. The first segment
                // and descriptor came from revision 1, and the later queries see revision 2.
                try {
                    verifyHead(reader, 1, refs, (ordinal, payload) -> {
                        if (ordinal == 0) {
                            require(write(writer, folder, next), "Released writer did not commit revision 2");
                        }
                    });
                    throw new AssertionError("Mixed autocommit read passed verification");
                } catch (IllegalStateException mixed) {
                    if (!"Body digest mismatch".equals(mixed.getMessage())) throw mixed;
                }

                reader.beginTransactionNonExclusive();
                try {
                    require(after.equals(hex(verifyHead(reader, 2, refs))), "New reader missed the replacement");
                } finally {
                    reader.endTransaction();
                }
                require(count(writer, "SELECT count(*) FROM operation_resource") == 32,
                        "Wrong resource receipt count");
            }
        }
        System.out.println("OVERLAP LOCKED_WHILE_READING REJECTED_MIXED_AUTOCOMMIT COMMITTED_AFTER_READ "
                + before + " " + after);
    }

    private static final String STAGE_PREFIX = "verified-s2-";
    private static final String STAGE_SUFFIX = ".part";

    private static int sweepStaging(Path directory) throws IOException {
        int removed = 0;
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory, STAGE_PREFIX + "*" + STAGE_SUFFIX)) {
            for (Path file : files) {
                if (!file.getFileName().toString().matches("verified-s2-[0-9]+[.]part")
                        || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) continue;
                Files.delete(file);
                removed++;
            }
        }
        return removed;
    }

    private static void createStagingDirectory(File directory) throws IOException {
        Files.createDirectory(directory.toPath(),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
    }

    private static final class StagedCheckpoint implements AutoCloseable {
        final File file;

        StagedCheckpoint(File folder) throws IOException {
            file = Files.createTempFile(folder.toPath(), STAGE_PREFIX, STAGE_SUFFIX,
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))).toFile();
        }

        @Override public void close() throws IOException {
            Files.delete(file.toPath());
        }
    }

    // Only the caller that receives the verified handle may read the private staging file.
    private static StagedCheckpoint stageSnapshot(SQLiteDatabase db, File folder, int revision,
                                                  Map<String, Long> refs, ReadSegment afterWrite) throws Exception {
        require(!db.inTransaction(), "Staging requires its own read transaction");
        StagedCheckpoint staged = new StagedCheckpoint(folder);
        try {
            db.beginTransactionNonExclusive();
            try {
                try (FileOutputStream output = new FileOutputStream(staged.file)) {
                    verifyHead(db, revision, refs, (ordinal, payload) -> {
                        output.write(payload);
                        afterWrite.accept(ordinal, payload);
                    });
                }
                db.setTransactionSuccessful();
            } finally {
                db.endTransaction();
            }
            return staged;
        } catch (Exception | Error failure) {
            try {
                staged.close();
            } catch (IOException cleanupFailure) {
                failure.addSuppressed(cleanupFailure);
            }
            throw failure;
        }
    }

    private static void verifyStagedFile(StagedCheckpoint staged, File source, String expected) throws Exception {
        require(staged.file.length() == source.length(), "Staged length changed");
        MessageDigest digest = sha();
        byte[] segment = new byte[SEGMENT];
        try (FileInputStream input = new FileInputStream(staged.file)) {
            int read;
            while ((read = input.read(segment)) != -1) digest.update(segment, 0, read);
        }
        require(expected.equals(hex(digest.digest())), "Staged digest changed");
    }

    private static void verifyStaging(File folder, String schema, String before, String after) throws Exception {
        File file = new File(folder, "s2-staging.sqlite");
        File staging = new File(folder, "snapshot-staging");
        createStagingDirectory(staging);
        File beforeBody = new File(folder, "s2-before.bin");
        File afterBody = new File(folder, "s2-after.bin");
        String[] first = {folder.getPath(), "write", "1", before, "none", before};
        String[] next = {folder.getPath(), "write", "2", after, "none", before};
        Map<String, Long> refs = resources(folder);
        ReadSegment accept = (ordinal, payload) -> {};
        try (SQLiteDatabase writer = openFixture(file)) {
            for (String sql : schema.split(";")) writer.execSQL(sql);
            require(write(writer, folder, first), "Could not seed staging base");
            try (SQLiteDatabase reader = openFixture(file)) {
                IOException interrupted = new IOException("Synthetic staging write failure after the first segment");
                try (StagedCheckpoint unexpected = stageSnapshot(reader, staging, 1, refs, (ordinal, payload) -> {
                    require(ordinal == 0 && payload.length == SEGMENT, "Missing first write");
                    throw interrupted;
                })) {
                    throw new AssertionError("Incomplete stage was delivered");
                } catch (IOException failure) {
                    require(failure == interrupted && failure.getSuppressed().length == 0, "Wrong I/O outcome");
                }
                require(staging.list().length == 0 && !reader.inTransaction(), "Failed stage retained responsibility");
                require(count(writer, "SELECT count(*) FROM operation") == 1, "Failed stage changed the ledger");

                try (StagedCheckpoint old = stageSnapshot(reader, staging, 1, refs, accept)) {
                    require(!reader.inTransaction(), "Stage delivered with an open transaction");
                    require(write(writer, folder, next), "Consumer held the SQLite writer slot");
                    verifyStagedFile(old, beforeBody, before);
                    try (StagedCheckpoint current = stageSnapshot(reader, staging, 2, refs, accept)) {
                        verifyStagedFile(current, afterBody, after);
                    }
                }

                writer.execSQL("UPDATE checkpoint_segment SET payload=zeroblob(length(payload)) "
                        + "WHERE ordinal=(SELECT max(ordinal) FROM checkpoint_segment)");
                try (StagedCheckpoint unexpected = stageSnapshot(reader, staging, 2, refs, accept)) {
                    throw new AssertionError("Corrupt stage was delivered");
                } catch (IllegalStateException corrupt) {
                    if (!"Body digest mismatch".equals(corrupt.getMessage())) throw corrupt;
                }
                require(staging.list().length == 0 && !reader.inTransaction(), "Corrupt stage retained responsibility");
                require(count(writer, "SELECT count(*) FROM operation") == 2, "Rejected stage changed the ledger");
                require(count(writer, "SELECT count(*) FROM operation_resource") == 32, "Resource references changed");
                require(count(writer, "SELECT count(*) FROM checkpoint_segment "
                        + "WHERE ordinal=(SELECT max(ordinal) FROM checkpoint_segment) AND payload=zeroblob(length(payload))")
                        == 1, "Rejected stage changed the damaged row");
            }
        }
        System.out.println("STAGED " + beforeBody.length() + " " + afterBody.length()
                + " COMMITTED_WITH_OLD_STAGE IO_RECLAIMED CORRUPT_RECLAIMED " + before + " " + after);
    }

    private static File crashStagingDirectory(File folder) {
        return new File(folder, "crash-read-staging");
    }

    private static File crashStagingDatabase(File folder) {
        return new File(folder, "s2-crash-staging.sqlite");
    }

    private static void prepareStagingRecovery(File folder, String schema, String before) throws Exception {
        File staging = crashStagingDirectory(folder);
        createStagingDirectory(staging);
        Files.write(new File(staging, "keep.txt").toPath(), new byte[]{42});
        Files.createSymbolicLink(new File(staging, "verified-s2-1.part").toPath(),
                new File(folder, "s2-before.bin").toPath());
        try (SQLiteDatabase db = openFixture(crashStagingDatabase(folder))) {
            for (String sql : schema.split(";")) db.execSQL(sql);
            String[] first = {folder.getPath(), "write", "1", before, "none", before};
            require(write(db, folder, first), "Could not seed crash fixture");
        }
        System.out.println("STAGING_READY");
    }

    private static void verifyLiveOwner(File folder, String expected) throws Exception {
        java.lang.Process rival = new ProcessBuilder("/system/bin/app_process", "/system/bin",
                SqliteS2Android.class.getName(), folder.getPath(), "staging-recover", expected)
                .redirectErrorStream(true).start();
        try {
            require(rival.waitFor(10, TimeUnit.SECONDS), "Live owner probe did not exit");
            try (BufferedReader response = new BufferedReader(new InputStreamReader(rival.getInputStream()))) {
                require(rival.exitValue() == 0 && "OWNER_BUSY".equals(response.readLine()),
                        "Live owner's stage was not protected");
            }
        } finally {
            if (rival.isAlive()) rival.destroyForcibly();
        }
    }

    private static void stagingAfterCut(File folder, String action, String expected) throws Exception {
        File staging = crashStagingDirectory(folder);
        Path path = staging.toPath();
        require(Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS), "Missing crash staging directory");
        // Keep this lock file at a stable path. Removing it could allow two live owners.
        try (FileChannel channel = FileChannel.open(path.resolve("owner.lock"), StandardOpenOption.CREATE,
                StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
             FileLock owner = channel.tryLock()) {
            if (owner == null) {
                require("staging-recover".equals(action), "Unexpected active staging owner");
                System.out.println("OWNER_BUSY");
                return;
            }
            File source = new File(folder, "s2-before.bin");
            Map<String, Long> refs = resources(folder);
            try (SQLiteDatabase db = openFixture(crashStagingDatabase(folder))) {
                if ("staging-recover".equals(action)) {
                    int removed = sweepStaging(path);
                    require(Files.isSymbolicLink(path.resolve("verified-s2-1.part"))
                                    && Files.readAllBytes(path.resolve("keep.txt"))[0] == 42,
                            "Recovery changed an unrelated entry");
                    require(count(db, "SELECT count(*) FROM operation") == 1
                                    && count(db, "SELECT count(*) FROM operation_resource") == 16,
                            "Recovery changed the committed ledger");
                    try (StagedCheckpoint fresh = stageSnapshot(db, staging, 1, refs, (ordinal, payload) -> {})) {
                        verifyStagedFile(fresh, source, expected);
                    }
                    require(sweepStaging(path) == 0, "Recovery left owned files");
                    System.out.println("STAGING_RECOVERED " + removed + " " + expected);
                    return;
                }
                require("staging-cut-first".equals(action) || "staging-cut-delivered".equals(action),
                        "Unknown staging phase");
                try (StagedCheckpoint staged = stageSnapshot(db, staging, 1, refs, (ordinal, payload) -> {
                    if (ordinal == 0) cut(action, "staging-cut-first");
                })) {
                    require(!db.inTransaction() && staged.file.length() == source.length(), "Missing handoff");
                    verifyLiveOwner(folder, expected);
                    require(staged.file.length() == source.length(), "Rival changed a live stage");
                    System.out.println("LIVE_OWNER_PROTECTED");
                    cut(action, "staging-cut-delivered");
                }
                throw new AssertionError("Staging cut was not reached");
            }
        }
    }

    public static void main(String[] args) throws Exception {
        File folder = new File(args[0]);
        require(folder.getCanonicalPath().matches("/data/local/tmp/notecore-s2-[a-f0-9]+"), "Invalid fixture path");
        if ("staging-prepare".equals(args[1])) {
            prepareStagingRecovery(folder, args[2], args[3]);
            return;
        }
        if (args[1].startsWith("staging-")) {
            stagingAfterCut(folder, args[1], args[2]);
            return;
        }
        if ("verify-staging".equals(args[1])) {
            verifyStaging(folder, args[2], args[3], args[4]);
            return;
        }
        if ("verify-overlap".equals(args[1])) {
            verifyOverlap(folder, args[2], args[3], args[4]);
            return;
        }
        if ("verify-historical-resources".equals(args[1])) {
            verifyHistoricalResources(folder, args[2]);
            return;
        }
        try (SQLiteDatabase db = openFixture(new File(folder, "s2.sqlite"))) {
            switch (args[1]) {
                case "init":
                    for (String sql : args[2].split(";")) db.execSQL(sql);
                    System.out.println("SQLITE " + DatabaseUtils.stringForQuery(db, "SELECT sqlite_version()", null));
                    return;
                case "write":
                    try {
                        System.out.println(write(db, folder, args) ? "COMMITTED" : "REPLAYED");
                    } catch (ReplayConflict conflict) {
                        System.out.println("REJECTED operation conflict");
                    } catch (RepairRequired failure) {
                        System.out.println("REPAIR_REQUIRED");
                    }
                    return;
                case "verify":
                    int revision = Integer.parseInt(args[2]);
                    db.beginTransactionNonExclusive();
                    try {
                        require(count(db, "SELECT count(*) FROM operation") == revision, "Wrong operation count");
                        require(count(db, "SELECT count(*) FROM operation_manifest") == revision, "Wrong manifest count");
                        require(count(db, "SELECT count(*) FROM operation_resource") == revision * 16L,
                                "Wrong resource reference count");
                        if (revision == 0) {
                            require(count(db, "SELECT count(*) FROM document") == 0, "Unexpected head");
                            require(count(db, "SELECT count(*) FROM checkpoint_segment") == 0, "Unexpected segments");
                        } else {
                            require(args[3].equals(hex(verifyHead(db, revision, resources(folder)))), "Wrong fixture digest");
                        }
                    } finally {
                        db.endTransaction();
                    }
                    System.out.println("VERIFIED " + revision);
                    return;
                case "verify-oversize":
                    db.beginTransactionNonExclusive();
                    try {
                        verifyHead(db, 2, resources(folder));
                    } catch (InvalidSegment failure) {
                        require(failure.ordinal == 1, "Unexpected invalid segment");
                        System.out.println("REJECTED oversized segment 1");
                        return;
                    } finally {
                        db.endTransaction();
                    }
                    throw new AssertionError("Oversized row reached the checkpoint");
                case "oversize":
                    db.execSQL("UPDATE checkpoint_segment SET payload=zeroblob(?) WHERE ordinal=1",
                            new Object[]{3 * 1024 * 1024});
                    return;
                default:
                    throw new IllegalArgumentException("Unknown action");
            }
        }
    }
}
