package com.yowyob.fleet.infrastructure.config;

import com.yowyob.fleet.application.service.VehicleTypeService;
import com.yowyob.fleet.domain.ports.in.AuthUseCase;
import com.yowyob.fleet.domain.ports.out.AuthPort;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.resources.BrandR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.resources.FuelTypeR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.resources.ManufacturerR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.resources.TransmissionTypeR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.resources.UsageTypeR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.resources.VehicleColorR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.resources.VehicleModelR2dbcRepository;
import com.yowyob.fleet.infrastructure.adapters.outbound.persistence.repository.resources.VehicleSizeR2dbcRepository;
import com.yowyob.fleet.infrastructure.config.bootstrap.InitialDataLoader;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.repository.reactive.ReactiveCrudRepository;
import org.springframework.http.HttpHeaders;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class InitialDataLoaderTest {

    private final AuthPort auth = mock(AuthPort.class);
    private final VehicleTypeService types = mock(VehicleTypeService.class);
    private final ManufacturerR2dbcRepository mfr = mock(ManufacturerR2dbcRepository.class);
    private final BrandR2dbcRepository brands = mock(BrandR2dbcRepository.class);
    private final VehicleModelR2dbcRepository models = mock(VehicleModelR2dbcRepository.class);
    private final VehicleSizeR2dbcRepository sizes = mock(VehicleSizeR2dbcRepository.class);
    private final UsageTypeR2dbcRepository usages = mock(UsageTypeR2dbcRepository.class);
    private final FuelTypeR2dbcRepository fuels = mock(FuelTypeR2dbcRepository.class);
    private final TransmissionTypeR2dbcRepository transmissions = mock(TransmissionTypeR2dbcRepository.class);
    private final VehicleColorR2dbcRepository colors = mock(VehicleColorR2dbcRepository.class);
    private final List<ReactiveCrudRepository<?, ?>> repos = List.of(mfr, brands, models, sizes, usages, fuels, transmissions, colors);

    private InitialDataLoader loader(boolean demo) {
        InitialDataLoader l = new InitialDataLoader(auth, types, mfr, brands, models, sizes, usages, fuels, transmissions, colors);
        ReflectionTestUtils.setField(l, "adminEmail", "root@x.cm");
        ReflectionTestUtils.setField(l, "adminPrincipal", "root@x.cm");
        ReflectionTestUtils.setField(l, "adminPassword", "pw");
        ReflectionTestUtils.setField(l, "adminUsername", "root");
        ReflectionTestUtils.setField(l, "adminPhone", "+237");
        ReflectionTestUtils.setField(l, "adminFirstName", "Root");
        ReflectionTestUtils.setField(l, "adminLastName", "Admin");
        ReflectionTestUtils.setField(l, "demoDataEnabled", demo);
        return l;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void stubCatalog(long count) {
        when(types.getAllTypes()).thenReturn((Flux) (count > 0 ? Flux.just(new Object()) : Flux.empty()));
        when(types.createType(any())).thenReturn(Mono.empty());
        for (ReactiveCrudRepository repo : repos) {
            when(repo.count()).thenReturn(Mono.just(count));
            when(repo.save(any())).thenAnswer(i -> Mono.just(i.getArgument(0)));
        }
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void emptyDatabase_seedsTenEntriesPerCatalogAndRegistersSuperAdmin() {
        stubCatalog(0);
        when(auth.login("root@x.cm", "pw")).thenReturn(Mono.error(new IllegalStateException("unknown user")));
        when(auth.registerInRemote(any())).thenReturn(Mono.empty());
        loader(false).run();

        // 11 types de véhicules (dont la remorque légère), 10 entrées pour les autres catalogues.
        verify(types, times(11)).createType(any());
        for (ReactiveCrudRepository repo : repos) {
            verify(repo, times(10)).save(any());
        }
        ArgumentCaptor<AuthUseCase.RegisterCommand> c = ArgumentCaptor.forClass(AuthUseCase.RegisterCommand.class);
        verify(auth).registerInRemote(c.capture());
        assertEquals(List.of("FLEET_ADMIN", "FLEET_SUPER_ADMIN"), c.getValue().roles());
        assertEquals("root", c.getValue().username());
    }

    @Test
    void populatedDatabase_seedsNothingAndExistingAdminLogsIn() {
        stubCatalog(5);
        when(auth.login("root@x.cm", "pw")).thenReturn(Mono.just(new AuthPort.AuthResponse("a", "r", null)));
        loader(false).run();
        verify(types, never()).createType(any());
        verify(mfr, never()).save(any());
        verify(auth, never()).registerInRemote(any());
    }

    @Test
    void demoMode_skipsSuperAdmin_andConflictsOrFailuresDoNotBreakStartup() {
        stubCatalog(5);
        loader(true).run();
        verify(auth, never()).login(any(), any());

        when(auth.login(any(), any())).thenReturn(Mono.error(new IllegalStateException("x")));
        when(auth.registerInRemote(any())).thenReturn(Mono.error(
                WebClientResponseException.create(409, "Conflict", new HttpHeaders(), new byte[0], null)));
        loader(false).run();
        when(auth.registerInRemote(any())).thenReturn(Mono.error(new IllegalStateException("kernel down")));
        loader(false).run();
        verify(auth, times(2)).registerInRemote(any());
    }
}
