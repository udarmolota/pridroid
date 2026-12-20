package com.pridroid;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Minimal directory→zip packer. Used to turn a freshly-downloaded DLC/mod folder into a single
 * portable archive in the public /Download/PriDroid folder, which {@link ModImporter} then unwraps
 * into an instance by finding Prison Architect's manifest.txt marker. {@link #zipGameDir} packs the
 * Steam game download into the zip the instance is then installed from.
 */
public final class ZipUtil {

    private ZipUtil() {}

    /** Zip the entire contents of {@code srcDir} into {@code destZip} (entries relative to srcDir). */
    public static void zipDir(File srcDir, File destZip) throws IOException {
        File parent = destZip.getParentFile();
        if (parent != null) parent.mkdirs();
        try (ZipOutputStream zos = new ZipOutputStream(
                new BufferedOutputStream(new FileOutputStream(destZip)))) {
            addEntries(srcDir, srcDir, zos);
        }
    }

    private static void addEntries(File root, File current, ZipOutputStream zos) throws IOException {
        File[] kids = current.listFiles();
        if (kids == null) return;
        for (File f : kids) {
            // Skip DepotDownloader's bookkeeping dir — not part of the content.
            if (f.isDirectory() && f.getName().equals(".DepotDownloader")) continue;
            String rel = root.toURI().relativize(f.toURI()).getPath();  // forward-slash relative path
            if (f.isDirectory()) {
                if (!rel.endsWith("/")) rel += "/";
                zos.putNextEntry(new ZipEntry(rel));
                zos.closeEntry();
                addEntries(root, f, zos);
            } else {
                zos.putNextEntry(new ZipEntry(rel));
                try (InputStream in = new FileInputStream(f)) {
                    copy(in, zos);
                }
                zos.closeEntry();
            }
        }
    }

    /** Says whether a file (by its forward-slash path relative to the packed folder) is left out. */
    public interface Exclude { boolean test(String rel); }
    /** Bytes packed so far (of every file, in input size). */
    public interface Bytes { void packed(long total); }
    /** False to stop packing (a cancel); the caller deletes the half-written zip. */
    public interface KeepGoing { boolean get(); }

    /**
     * Pack a downloaded game folder into a zip the ZIP installer takes as is: entries relative to
     * {@code srcDir} with forward slashes, so the game root (binary, *.dat, lib64/...) is the zip root.
     *
     * Prison Architect's *.dat archives are already RAR-compressed and make up most of the bytes, so
     * they are STORED (deflating them costs minutes of phone CPU for nothing; STORED needs the CRC
     * up front, which costs one extra read). Everything else is deflated at the fastest level.
     * Unix modes are not kept: the installer sets the exec bit on the binary itself.
     *
     * @return false if {@code keepGoing} stopped it (the zip is then incomplete)
     */
    public static boolean zipGameDir(File srcDir, File destZip, Exclude exclude, Bytes bytes,
                                     KeepGoing keepGoing) throws IOException {
        File parent = destZip.getParentFile();
        if (parent != null) parent.mkdirs();
        long[] total = {0L};
        try (ZipOutputStream zos = new ZipOutputStream(
                new BufferedOutputStream(new FileOutputStream(destZip), 1024 * 1024))) {
            zos.setLevel(java.util.zip.Deflater.BEST_SPEED);
            return addGameEntries(srcDir, srcDir, zos, exclude, bytes, keepGoing, total, new byte[256 * 1024]);
        }
    }

    private static boolean addGameEntries(File root, File current, ZipOutputStream zos, Exclude exclude,
                                          Bytes bytes, KeepGoing keepGoing, long[] total, byte[] buf)
            throws IOException {
        File[] kids = current.listFiles();
        if (kids == null) return true;
        java.util.Arrays.sort(kids);   // a stable entry order: the same download packs the same zip
        for (File f : kids) {
            if (keepGoing != null && !keepGoing.get()) return false;
            String rel = root.toURI().relativize(f.toURI()).getPath();  // forward-slash relative path
            if (f.isDirectory()) {
                if (!rel.endsWith("/")) rel += "/";
                zos.putNextEntry(new ZipEntry(rel));
                zos.closeEntry();
                if (!addGameEntries(root, f, zos, exclude, bytes, keepGoing, total, buf)) return false;
                continue;
            }
            if (exclude != null && exclude.test(rel)) continue;
            ZipEntry e = new ZipEntry(rel);
            if (rel.toLowerCase(java.util.Locale.ROOT).endsWith(".dat")) {
                java.util.zip.CRC32 crc = new java.util.zip.CRC32();
                try (InputStream in = new FileInputStream(f)) {
                    for (int n; (n = in.read(buf)) != -1; ) crc.update(buf, 0, n);
                }
                e.setMethod(ZipEntry.STORED);
                e.setSize(f.length());
                e.setCompressedSize(f.length());
                e.setCrc(crc.getValue());
            }
            zos.putNextEntry(e);
            try (InputStream in = new FileInputStream(f)) {
                for (int n; (n = in.read(buf)) != -1; ) {
                    zos.write(buf, 0, n);
                    total[0] += n;
                    if (bytes != null) bytes.packed(total[0]);
                    if (keepGoing != null && !keepGoing.get()) return false;   // big .dat files
                }
            }
            zos.closeEntry();
        }
        return true;
    }

    private static void copy(InputStream in, OutputStream out) throws IOException {
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
    }
}
