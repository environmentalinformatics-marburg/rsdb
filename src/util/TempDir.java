package util;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;

public final class TempDir implements AutoCloseable {
	private final Path path;

	private TempDir(Path path) { this.path = path; }

	public static TempDir create(String prefix) throws IOException {
		return new TempDir(Files.createTempDirectory(prefix));
	}

	public Path path() { return path; }

	@Override
	public void close() throws IOException {
		if (!Files.exists(path)) return;
		try (var paths = Files.walk(path)) {
			for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) {
				Files.deleteIfExists(p);
			}
		}
	}
}
