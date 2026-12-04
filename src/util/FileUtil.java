package util;

import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.CopyOption;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.FileSystemException;
import java.nio.file.FileVisitResult;
import java.nio.file.FileVisitor;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.Arrays;
import java.util.Map;

import org.tinylog.Logger;
import org.yaml.snakeyaml.Yaml;

public class FileUtil {

	private static class FolderSizeVisitor implements FileVisitor<Path> {
		public long size = 0;
		@Override
		public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
			return FileVisitResult.CONTINUE;
		}

		@Override
		public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
			size += attrs.size();
			return FileVisitResult.CONTINUE;
		}

		@Override
		public FileVisitResult visitFileFailed(Path file, IOException exc) throws IOException {
			return FileVisitResult.CONTINUE;
		}

		@Override
		public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
			return FileVisitResult.CONTINUE;
		}		
	}

	public static long getFolderSize(Path path) throws IOException {
		FolderSizeVisitor fileSizeVisitor = new FolderSizeVisitor();
		Files.walkFileTree(path, fileSizeVisitor);
		return fileSizeVisitor.size;
	}


	private static boolean sameContent(String text, Path file) throws IOException {
		if (!Files.exists(file)) {
			return false;
		}
		return text.equals(new String(Files.readAllBytes(file), StandardCharsets.UTF_8));
	}

	private static boolean sameContent(Path a, Path b) throws IOException {
		if (!Files.exists(a) || !Files.exists(b)) {
			return false;
		}
		if (Files.size(a) != Files.size(b)) {
			return false;
		}

		return Arrays.equals(Files.readAllBytes(a), Files.readAllBytes(b));
	}

	private static final int MAX_BACKUPS = 9;

	private static void backup(Path file) {
		if (!Files.exists(file)) {
			return;
		}

		try {
			if (Files.size(file) == 0) {
				return;
			}

			Path newest = backupPath(file, 1);
			if (sameContent(file, newest)) {
				return;
			}

			Files.deleteIfExists(backupPath(file, MAX_BACKUPS));
			for (int i = MAX_BACKUPS - 1; i >= 1; i--) {
				Path from = backupPath(file, i);
				Path to = backupPath(file, i + 1);
				if (Files.exists(from)) {
					moveAtomically(from, to);
				}
			}

			atomicCopy(file, backupPath(file, 1));
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	private static Path backupPath(Path file, int n) {
		return file.resolveSibling(file.getFileName() + "." + n + ".bak");
	}

	private static final int MOVE_MAX_TRIES = 50;
	private static final long MOVE_DELAY_START_MS = 10;
	private static final long MOVE_DELAY_MAX_MS = 100;

	private static void moveAtomically(Path source, Path target) throws IOException {
		try {
			moveWithRetry(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
		} catch (AtomicMoveNotSupportedException e) {
			moveWithRetry(source, target, StandardCopyOption.REPLACE_EXISTING);
		}
	}

	private static void moveWithRetry(Path source, Path target, CopyOption... options) throws IOException {
		long delay = MOVE_DELAY_START_MS;
		for (int count = 1; ; count++) {
			try {
				Files.move(source, target, options);
				if (count > 1) {
					Logger.warn("move succeeded after " + count + " tries: " + source + " -> " + target);
				}
				return;
			} catch (AtomicMoveNotSupportedException e) {
				throw e;
			} catch (NoSuchFileException | FileAlreadyExistsException | DirectoryNotEmptyException e) {
				throw e;
			} catch (FileSystemException e) {
				if (count >= MOVE_MAX_TRIES) {
					throw e;
				}
				if (count == 1) {
					Logger.warn("move failed, retrying (file locked?): " + source + " -> " + target + " : " + e.getMessage());
				} else {
					Logger.debug("move failed, retrying (try " + count + " of " + MOVE_MAX_TRIES + "): " + source + " -> " + target + " : " + e.getMessage());
				}
			}

			try {
				Thread.sleep(delay);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new IOException("interrupted while moving " + source + " to " + target, e);
			}
			delay = Math.min(delay * 2, MOVE_DELAY_MAX_MS);
		}
	}

	private static void atomicCopy(Path source, Path target) throws IOException {
		Path dir = target.getParent();
		if (dir == null) {
			throw new RuntimeException("no parent directory for " + target);
		}
		Path tmp = Files.createTempFile(dir, "bak", ".tmp");
		try {
			try (FileChannel in = FileChannel.open(source, StandardOpenOption.READ);
					FileChannel out = FileChannel.open(tmp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING)) {
				long size = in.size();
				long pos = 0;
				while (pos < size) {
					long n = in.transferTo(pos, size - pos, out);
					if (n <= 0) {
						throw new IOException("incomplete copy: " + source);
					}
					pos += n;
				}
				out.force(true);
			}

			try {
				Files.setPosixFilePermissions(tmp, Files.getPosixFilePermissions(source));
			} catch (UnsupportedOperationException e) {} // ignored

			moveAtomically(tmp, target);
		} finally {
			try {
				Files.deleteIfExists(tmp);
			} catch (IOException e) {} // ignored
		}
	}

	public static void writeSafeYAML(Path path, Map<String, Object> map, boolean backups) {
		Path abs = path.toAbsolutePath().normalize();
		Path dir = abs.getParent();
		if (dir == null) {
			throw new RuntimeException("no parent directory for " + path);
		}

		try {
			Yaml yaml = new Yaml();
			String text = yaml.dump(map);

			if (sameContent(text, abs)) {
				return;
			}

			Path tmp = Files.createTempFile(dir, "meta", ".tmp");
			try {
				try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
						Writer out = Channels.newWriter(ch, StandardCharsets.UTF_8)) {
					out.write(text);
					out.flush();
					ch.force(true);
				}

				if (Files.exists(abs)) {
					try {
						Files.setPosixFilePermissions(tmp, Files.getPosixFilePermissions(abs));
					} catch (UnsupportedOperationException e) {} // ignored
				}

				if(backups) {
					backup(abs);
				}

				moveAtomically(tmp, abs);

				try (FileChannel dirCh = FileChannel.open(dir, StandardOpenOption.READ)) {
					dirCh.force(true);
				} catch (IOException e) {} // ignored

			} finally {
				try {
					Files.deleteIfExists(tmp);
				} catch (IOException e) {} // ignored
			}
		} catch (IOException e) {
			throw new UncheckedIOException(e);
		}
	}

	public static void readYAML() {

	}

}
