// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Unpacks APK bundle/asset subtrees into the guest filesystem with world-readable/executable
 * modes so non-root guest processes can traverse and read them under guest access(2) checks.
 */
final class BundleAssets {
    private BundleAssets() { }

    interface ModeSetter {
        void chmod(File f, int mode) throws IOException;
    }

    static int install(File archive, String prefix, File to, boolean executableFiles) throws IOException {
        return install(archive, prefix, to, executableFiles, BundleAssets::setPosixMode, null);
    }

    /**
     * Copies every file entry under {@code prefix} from {@code archive} into {@code to},
     * returning the number of matching file entries.
     */
    static int install(File archive, String prefix, File to, boolean executableFiles, ModeSetter chmod)
            throws IOException {
        return install(archive, prefix, to, executableFiles, chmod, null);
    }

    /** Returns a deterministic stamp file path outside the guest root for {@code prefix} and {@code to}. */
    static File stampFile(File stampDir, String prefix, File to) throws IOException {
        String key = prefix + "\0" + to.getCanonicalPath();
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(Character.forDigit((b >>> 4) & 0xf, 16));
                hex.append(Character.forDigit(b & 0xf, 16));
            }
            return new File(stampDir, hex + ".stamp");
        } catch (NoSuchAlgorithmException e) {
            throw new AssertionError(e);
        }
    }

    private static final class StampedEntry {
        final File file;
        final int mode;

        StampedEntry(File file, int mode) {
            this.file = file;
            this.mode = mode;
        }
    }

    /**
     * Copies every file entry under {@code prefix} from {@code archive} into {@code to},
     * returning the number of matching file entries. When {@code stampFile} is non-null and its
     * recorded archive fingerprint and per-file metadata match the live files on disk, skips
     * opening {@code archive} and comparing file contents while still ensuring POSIX modes.
     */
    static int install(File archive, String prefix, File to, boolean executableFiles, ModeSetter chmod,
                       File stampFile) throws IOException {
        File root = to.getCanonicalFile();
        String rootPrefix = root.getPath() + File.separator;
        String header = stampFile != null ? stampHeader(archive, prefix, root, executableFiles) : null;
        if (stampFile != null) {
            int fast = tryFastSkip(stampFile, header, to, rootPrefix, chmod);
            if (fast > 0) return fast;
        }
        int files = 0;
        Set<File> verifiedDirs = new HashSet<>();
        List<String> manifest = stampFile != null ? new ArrayList<>() : null;
        boolean canStamp = stampFile != null;
        try (ZipFile apk = new ZipFile(archive)) {
            for (Enumeration<? extends ZipEntry> all = apk.entries(); all.hasMoreElements(); ) {
                ZipEntry e = all.nextElement();
                if (e.isDirectory() || !e.getName().startsWith(prefix)) continue;
                String rel = e.getName().substring(prefix.length());
                File f = new File(to, rel);
                if (!f.getCanonicalPath().startsWith(rootPrefix)) continue;
                files++;
                File parent = f.getParentFile();
                if (!parent.isDirectory() && !parent.mkdirs())
                    throw new IOException("cannot create bundle directory: " + parent);
                ensureDirModes(parent, to, verifiedDirs, chmod);
                byte[] bytes;
                try (InputStream in = apk.getInputStream(e)) {
                    bytes = readAll(in);
                }
                int mode = (executableFiles || isMachO(bytes)) ? 0755 : 0644;
                if (f.exists() && f.length() == bytes.length && Arrays.equals(bytes, readAll(f))) {
                    chmod.chmod(f, mode);
                } else {
                    // A new file, not the old one written over: a process that has it mapped keeps its own.
                    File fresh = new File(f.getPath() + ".new");
                    try (OutputStream out = new FileOutputStream(fresh)) {
                        out.write(bytes);
                    }
                    chmod.chmod(fresh, mode);
                    if (!fresh.renameTo(f)) throw new IOException("cannot put " + f + " in place");
                }
                if (canStamp) {
                    if (rel.indexOf('\t') >= 0 || rel.indexOf('\n') >= 0 || rel.indexOf('\r') >= 0) {
                        canStamp = false;
                    } else {
                        manifest.add(Integer.toOctalString(mode) + "\t" + f.length() + "\t"
                                + f.lastModified() + "\t" + rel);
                    }
                }
            }
        }
        if (stampFile != null) {
            if (canStamp && files > 0) {
                writeStamp(stampFile, header, manifest);
            } else {
                stampFile.delete();
            }
        }
        return files;
    }

    private static String stampHeader(File archive, String prefix, File root, boolean executableFiles)
            throws IOException {
        return "v1\t" + archive.getCanonicalPath() + "\t" + archive.length() + "\t"
                + archive.lastModified() + "\t" + prefix + "\t" + root.getPath() + "\t"
                + (executableFiles ? 1 : 0);
    }

    private static int tryFastSkip(File stampFile, String expectedHeader, File to, String rootPrefix,
                                   ModeSetter chmod) throws IOException {
        if (!stampFile.isFile()) return 0;
        List<String> lines;
        try {
            lines = Files.readAllLines(stampFile.toPath(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return 0;
        }
        if (lines.size() < 2 || !expectedHeader.equals(lines.get(0))) return 0;
        List<StampedEntry> entries = new ArrayList<>(lines.size() - 1);
        for (int i = 1; i < lines.size(); i++) {
            String line = lines.get(i);
            int t1 = line.indexOf('\t');
            int t2 = t1 >= 0 ? line.indexOf('\t', t1 + 1) : -1;
            int t3 = t2 >= 0 ? line.indexOf('\t', t2 + 1) : -1;
            if (t1 <= 0 || t2 <= t1 + 1 || t3 <= t2 + 1 || t3 + 1 >= line.length()) return 0;
            int mode;
            long len;
            long mtime;
            try {
                mode = Integer.parseInt(line.substring(0, t1), 8);
                len = Long.parseLong(line.substring(t1 + 1, t2));
                mtime = Long.parseLong(line.substring(t2 + 1, t3));
            } catch (NumberFormatException e) {
                return 0;
            }
            String rel = line.substring(t3 + 1);
            File f = new File(to, rel);
            if (!f.isFile() || !f.getCanonicalPath().startsWith(rootPrefix)) return 0;
            if (f.length() != len || f.lastModified() != mtime) return 0;
            entries.add(new StampedEntry(f, mode));
        }
        Set<File> verifiedDirs = new HashSet<>();
        for (StampedEntry entry : entries) {
            ensureDirModes(entry.file.getParentFile(), to, verifiedDirs, chmod);
            chmod.chmod(entry.file, entry.mode);
        }
        return entries.size();
    }

    private static void writeStamp(File stampFile, String header, List<String> entries) {
        File parent = stampFile.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) return;
        File fresh = new File(stampFile.getPath() + ".new");
        StringBuilder sb = new StringBuilder();
        sb.append(header).append('\n');
        for (String line : entries) sb.append(line).append('\n');
        try {
            try (OutputStream out = new FileOutputStream(fresh)) {
                out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
            }
            Files.move(fresh.toPath(), stampFile.toPath(), StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            fresh.delete();
        }
    }

    private static void ensureDirModes(File dir, File stopAt, Set<File> verifiedDirs, ModeSetter chmod)
            throws IOException {
        for (File cur = dir; cur != null; cur = cur.getParentFile()) {
            if (verifiedDirs.add(cur)) chmod.chmod(cur, 0755);
            if (cur.equals(stopAt)) break;
        }
    }

    private static void setPosixMode(File f, int mode) throws IOException {
        Set<PosixFilePermission> perms = EnumSet.of(
                PosixFilePermission.OWNER_READ,
                PosixFilePermission.OWNER_WRITE,
                PosixFilePermission.GROUP_READ,
                PosixFilePermission.OTHERS_READ);
        if ((mode & 0111) != 0) {
            perms.add(PosixFilePermission.OWNER_EXECUTE);
            perms.add(PosixFilePermission.GROUP_EXECUTE);
            perms.add(PosixFilePermission.OTHERS_EXECUTE);
        }
        Files.setPosixFilePermissions(f.toPath(), perms);
    }

    private static boolean isMachO(byte[] b) {
        if (b.length < 4) return false;
        int m = ((b[0] & 0xff) << 24) | ((b[1] & 0xff) << 16) | ((b[2] & 0xff) << 8) | (b[3] & 0xff);
        return m == 0xFEEDFACE || m == 0xCEFAEDFE || m == 0xFEEDFACF || m == 0xCFFAEDFE
                || m == 0xCAFEBABE || m == 0xBEBAFECA;
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream all = new ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        for (int n; (n = in.read(buf)) > 0; ) all.write(buf, 0, n);
        return all.toByteArray();
    }

    private static byte[] readAll(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            return readAll(in);
        }
    }
}
