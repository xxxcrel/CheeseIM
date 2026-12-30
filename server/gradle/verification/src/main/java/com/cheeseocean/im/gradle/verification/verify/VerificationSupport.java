package com.cheeseocean.im.gradle.verification.verify;

import org.gradle.api.GradleException;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

final class VerificationSupport {

    private VerificationSupport() {
    }

    static List<File> sortedFiles(Set<File> files) {
        return files.stream()
                .sorted(Comparator.comparing(VerificationSupport::normalizedPath))
                .toList();
    }

    static String normalizedPath(File file) {
        return file.getPath().replace('\\', '/');
    }

    static String readUtf8(File file) {
        try {
            return Files.readString(file.toPath(), StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed to read source file: " + file, ex);
        }
    }

    static void finish(Path stampPath, List<String> violations) {
        if (!violations.isEmpty()) {
            try {
                Files.deleteIfExists(stampPath);
            } catch (IOException ex) {
                throw new UncheckedIOException("Failed to delete verification stamp: " + stampPath, ex);
            }
            throw new GradleException(String.join(System.lineSeparator(), violations));
        }
        try {
            Path parent = stampPath.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(stampPath, "OK\n", StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new UncheckedIOException("Failed to write verification stamp: " + stampPath, ex);
        }
    }
}
