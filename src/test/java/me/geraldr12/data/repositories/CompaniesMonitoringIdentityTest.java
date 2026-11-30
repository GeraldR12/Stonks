package me.geraldr12.data.repositories;

import me.geraldr12.Stonks;
import me.geraldr12.data.repositories.implementations.CompaniesRepository;
import me.geraldr12.data.services.CompaniesService;
import me.geraldr12.data.sources.yml.implementations.CompaniesYml;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CompaniesMonitoringIdentityTest {
    @TempDir Path root;

    @Test
    void mismatchedPersistedIdentityRejectsTheWholeSnapshot() {
        CompaniesRepository repository = mock(CompaniesRepository.class);
        when(repository.monitoringIds(10)).thenReturn(java.util.List.of(7L, 8L));
        var entity = new me.geraldr12.data.entities.CompanyEntity();
        entity.setId(8);
        entity.setHistoric(java.util.List.of());
        when(repository.getById(7L)).thenReturn(java.util.Optional.of(entity));
        var service = new CompaniesService(mock(Stonks.class), repository);
        assertThrows(IllegalStateException.class, () -> service.monitoringCompanies(10));
        verify(repository, never()).getById(8L);
    }

    @Test
    void duplicateNumericFilenamesFailBeforeLoadingAnyCompany() throws Exception {
        Path directory = Files.createDirectories(root.resolve("companies"));
        Files.writeString(directory.resolve("7.yml"), "id: 7\nname: canonical\n");
        Files.writeString(directory.resolve("0007.yml"), "broken: [\n");
        byte[] canonical = Files.readAllBytes(directory.resolve("7.yml"));
        byte[] alias = Files.readAllBytes(directory.resolve("0007.yml"));
        CompaniesYml source = mock(CompaniesYml.class);
        CompaniesRepository repository = new CompaniesRepository(root.toFile(), source);
        CompaniesService service = new CompaniesService(mock(Stonks.class), repository);

        assertThrows(IllegalStateException.class, () -> service.monitoringCompanies(10));

        verifyNoInteractions(source);
        assertArrayEquals(canonical, Files.readAllBytes(directory.resolve("7.yml")));
        assertArrayEquals(alias, Files.readAllBytes(directory.resolve("0007.yml")));
    }
}
