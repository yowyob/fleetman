package com.yowyob.fleet.infrastructure.adapters.outbound.external;

import com.yowyob.fleet.domain.model.Vehicle;
import com.yowyob.fleet.domain.ports.out.ExternalVehiclePort.VehicleRemoteContext;
import com.yowyob.fleet.infrastructure.adapters.inbound.rest.dto.VehicleRequest;
import org.junit.jupiter.api.Test;
import reactor.test.StepVerifier;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class FakeVehicleAdapterTest {

    private final FakeVehicleAdapter adapter = new FakeVehicleAdapter();
    private final UUID fleet = UUID.randomUUID();

    private VehicleRequest request(String plate, String vin, Integer year) {
        VehicleRequest r = mock(VehicleRequest.class);
        when(r.licensePlate()).thenReturn(plate);
        when(r.vehicleSerialNumber()).thenReturn(vin);
        when(r.fleetId()).thenReturn(fleet);
        when(r.manufacturingYear()).thenReturn(year);
        when(r.tankCapacity()).thenReturn(70.0);
        return r;
    }

    @Test
    void create_storesVehicleWithGeneratedVinWhenMissing() {
        Vehicle v = adapter.createRemoteVehicle(request("LT-1", null, 2020), "t", "Toyota", "Hilux", "DIESEL", "MANUAL",
                "white", VehicleRemoteContext.empty()).block();
        assertTrue(v.vehicleSerialNumber().startsWith("FAKE-VIN-"));
        assertEquals("AVAILABLE", v.status());
        assertEquals(v.id(), v.kernelResourceId());
        assertEquals("Toyota", v.brand());
        StepVerifier.create(adapter.getExternalVehicleInfo(v.id(), "t")).expectNext(v).verifyComplete();
        StepVerifier.create(adapter.getExternalVehicleInfo(UUID.randomUUID(), "t")).verifyComplete();
    }

    @Test
    void update_mergesWithExistingValues() {
        Vehicle v = adapter.createRemoteVehicle(request("LT-1", "VIN-1", 2020), "t", "A", "B", "C", "D", "E").block();
        VehicleRequest partial = request("LT-2", null, null);
        when(partial.fleetId()).thenReturn(null);
        when(partial.tankCapacity()).thenReturn(null);
        Vehicle u = adapter.updateRemoteVehicle(v.id(), partial, "t", "A2", "B2", "C2", "D2", "E2",
                VehicleRemoteContext.empty()).block();
        assertEquals("LT-2", u.licensePlate());
        assertEquals("VIN-1", u.vehicleSerialNumber());
        assertEquals(2020, u.manufacturingYear());
        assertEquals(fleet, u.fleetId());
        assertEquals(70.0, u.tankCapacity());
        assertEquals("A2", u.brand());

        UUID unknown = UUID.randomUUID();
        Vehicle fresh = adapter.updateRemoteVehicle(unknown, partial, "t", "A", "B", "C", "D", "E").block();
        assertEquals("AVAILABLE", fresh.status());
        assertEquals(unknown, fresh.kernelResourceId());
    }

    @Test
    void patch_convertsTypesAndIgnoresUnknownVehicle() {
        Vehicle v = adapter.createRemoteVehicle(request("LT-1", "VIN", 2020), "t", "A", "B", "C", "D", "E").block();
        Map<String, Object> updates = new HashMap<>();
        updates.put("color", "red");
        updates.put("manufacturingYear", "2019");
        updates.put("totalSeatNumber", 7);
        updates.put("tankCapacity", "55.5");
        updates.put("averageFuelConsumption", "n/a");
        updates.put("status", null);
        Vehicle p = adapter.patchRemoteVehicle(v.id(), updates, "t").block();
        assertEquals("red", p.color());
        assertEquals(2019, p.manufacturingYear());
        assertEquals(7, p.totalSeatNumber());
        assertEquals(55.5, p.tankCapacity());
        assertNull(p.averageFuelConsumption());
        assertNull(p.status());
        assertEquals("LT-1", p.licensePlate());
        StepVerifier.create(adapter.patchRemoteVehicle(UUID.randomUUID(), updates, "t")).verifyComplete();
    }

    @Test
    void delete_andSideOperations() {
        Vehicle v = adapter.createRemoteVehicle(request("LT-1", "VIN", 2020), "t", "A", "B", "C", "D", "E").block();
        StepVerifier.create(adapter.deleteRemoteVehicle(v.id(), "t")).verifyComplete();
        StepVerifier.create(adapter.getExternalVehicleInfo(v.id(), "t")).verifyComplete();
        StepVerifier.create(adapter.addImage(v.id(), null, "t"))
                .assertNext(url -> assertTrue(url.startsWith("/fake-images/"))).verifyComplete();
        StepVerifier.create(adapter.uploadDocument(v.id(), "X", null, "t")).verifyComplete();
        StepVerifier.create(adapter.deleteDocument(v.id(), "X", "t")).verifyComplete();
        StepVerifier.create(adapter.getImages(v.id(), "t")).verifyComplete();
        StepVerifier.create(adapter.deleteImage("i", "t")).verifyComplete();
        StepVerifier.create(adapter.getReferenceData("brands", "t")).verifyComplete();
        StepVerifier.create(adapter.assignDriverRemote(v.id(), UUID.randomUUID(), "t")).verifyComplete();
    }
}
