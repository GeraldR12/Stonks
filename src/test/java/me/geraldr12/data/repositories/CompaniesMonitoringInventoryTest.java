package me.geraldr12.data.repositories;

import me.geraldr12.data.repositories.implementations.CompaniesRepository;
import me.geraldr12.data.sources.yml.implementations.CompaniesYml;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import static org.mockito.Mockito.*;

class CompaniesMonitoringInventoryTest {
    @TempDir
    Path root;

    private CompaniesRepository repository() {
        return new CompaniesRepository(root.toFile(), new CompaniesYml(root.toFile()));
    }

    @Test
    void absentDirectoryFailsButGenuineEmptyDirectorySucceeds() throws Exception {
        assertThrows(IllegalStateException.class, () -> repository().monitoringIds(10));
        Files.createDirectory(root.resolve("companies"));
        assertEquals(List.of(), repository().monitoringIds(10));
    }

    @Test
    void nonDirectoryFails() throws Exception {
        Files.writeString(root.resolve("companies"), "not a directory");
        assertThrows(IllegalStateException.class, () -> repository().monitoringIds(10));
    }

    @Test
    void numericFilesAreInventoriedWithoutDeserialization() throws Exception {
        Path directory = Files.createDirectory(root.resolve("companies"));
        Files.writeString(directory.resolve("1.yml"), "not valid company yaml: [");
        Files.writeString(directory.resolve("0002.yml"), "");
        Files.writeString(directory.resolve("9223372036854775807.yml"), "");
        Files.writeString(directory.resolve("data.yml"), "not valid allocator yaml: [");
        Files.writeString(directory.resolve("data.yml.interrupted.tmp"), "partial");
        CompaniesYml source = mock(CompaniesYml.class);
        List<Long> ids = new CompaniesRepository(root.toFile(), source).monitoringIds(10);
        assertEquals(3, ids.size());
        assertTrue(ids.containsAll(List.of(1L, 2L, Long.MAX_VALUE)));
        verifyNoInteractions(source);
    }

    @Test
    void rejectsInvalidBounds() throws Exception {
        Files.createDirectory(root.resolve("companies"));
        assertThrows(IllegalArgumentException.class, () -> repository().monitoringIds(0));
        assertThrows(IllegalArgumentException.class, () -> repository().monitoringIds(-1));
    }

    @Test
    void boundsIdsAndExaminedEntriesIncludingIgnoredArtifacts() throws Exception {
        Path directory = Files.createDirectory(root.resolve("companies"));
        Files.writeString(directory.resolve("1.yml"), "");
        assertEquals(List.of(1L), repository().monitoringIds(1));
        Files.writeString(directory.resolve("2.yml"), "");
        assertThrows(IllegalStateException.class, () -> repository().monitoringIds(1));
        Files.delete(directory.resolve("1.yml"));
        Files.delete(directory.resolve("2.yml"));
        Files.writeString(directory.resolve("first.tmp"), "");
        Files.writeString(directory.resolve("second.tmp"), "");
        assertThrows(IllegalStateException.class, () -> repository().monitoringIds(1));
    }

    @Test
    void rejectsMalformedAndOverflowNamesAndNestedDirectories() throws Exception {
        Path directory = Files.createDirectory(root.resolve("companies"));
        for (String name : List.of("broken.yml", "-1.yml", "1.yaml", "9223372036854775808.yml", "README")) {
            Path file = Files.writeString(directory.resolve(name), "");
            assertThrows(IllegalStateException.class, () -> repository().monitoringIds(10), name);
            Files.delete(file);
        }
        Files.createDirectory(directory.resolve("1.yml"));
        assertThrows(IllegalStateException.class, () -> repository().monitoringIds(10));
    }

    @Test
    void rejectsUnreadableDirectoryWhenPermissionsCanBeEnforced() throws Exception {
        Path directory = Files.createDirectory(root.resolve("companies"));
        boolean changed = directory.toFile().setReadable(false, false);
        try {
            assumeTrue(changed && !Files.isReadable(directory), "permissions cannot deny reads here");
            assertThrows(IllegalStateException.class, () -> repository().monitoringIds(10));
        } finally {
            directory.toFile().setReadable(true, false);
        }
    }

    @Test
    void rejectsUnreadableFilesWhenPermissionsCanBeEnforced() throws Exception {
        Path directory = Files.createDirectory(root.resolve("companies"));
        Path file = Files.writeString(directory.resolve("1.yml"), "");
        boolean changed = file.toFile().setReadable(false, false);
        try {
            assumeTrue(changed && !Files.isReadable(file), "permissions cannot deny reads here");
            assertThrows(IllegalStateException.class, () -> repository().monitoringIds(10));
        } finally {
            file.toFile().setReadable(true, false);
        }
    }

    @Test
    void rejectsSymlinkDirectoryAndFilesWhenSupported() throws Exception {
        Path target = Files.createDirectory(root.resolve("target"));
        Path directory = root.resolve("companies");
        try {
            Files.createSymbolicLink(directory, target);
        } catch (UnsupportedOperationException | IOException | SecurityException e) {
            assumeTrue(false, "symbolic links unavailable: " + e.getClass().getSimpleName());
        }
        assertThrows(IllegalStateException.class, () -> repository().monitoringIds(10));
        Files.delete(directory);
        Files.createDirectory(directory);
        Path targetFile = Files.writeString(root.resolve("target.yml"), "");
        for (String name : List.of("1.yml", "data.yml", "ignored.tmp")) {
            Path link = Files.createSymbolicLink(directory.resolve(name), targetFile);
            assertThrows(IllegalStateException.class, () -> repository().monitoringIds(10), name);
            Files.delete(link);
        }
    }
}
