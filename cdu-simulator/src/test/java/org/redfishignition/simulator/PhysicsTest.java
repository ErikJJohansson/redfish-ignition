package org.redfishignition.simulator;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Physics without HTTP: the coolant has to add up before the JSON matters. */
class PhysicsTest {

    private static CduPhysics physics() {
        return new CduPhysics(SimulatorConfig.builder().noisePercent(0).build());
    }

    @Test
    void dutyPointMatchesTheFixture() {
        PhysicsSnapshot s = physics().snapshot();
        assertEquals(1472, s.secondaryFlowLitersPerMinute(), 5);
        assertEquals(32.0, s.secondarySupplyCelsius(), 0.1);
        assertEquals(44.0, s.secondaryReturnCelsius(), 0.3);
        assertEquals(620, s.secondarySupplyKpa(), 5);
        assertEquals(380, s.secondaryReturnKpa(), 2);
        assertEquals(21.0, s.primarySupplyCelsius(), 0.6);
        assertEquals(29.0, s.primaryReturnCelsius(), 0.6);
        assertEquals(78, s.pump(1).speedPercent(), 1);
        assertTrue(s.pump(2).standby());
        assertEquals(0, s.pump(2).speedPercent(), 0.01);
        assertEquals(28, s.filterDeltaKpa(), 1);
        assertEquals(72, s.reservoirLevelPercent(), 0.5);
    }

    @Test
    void energyBalanceClosesOnBothLoops() {
        CduPhysics physics = physics();
        physics.setSineProfile(250, Duration.ofHours(2));
        for (int i = 0; i < 24; i++) {
            physics.advance(Duration.ofMinutes(10));
            PhysicsSnapshot s = physics.snapshot();
            double secondary = CduPhysics.heatFor(s.secondaryFlowLitersPerMinute(),
                    s.secondaryDeltaCelsius(),
                    CduPhysics.SECONDARY_DENSITY_KG_M3, CduPhysics.SECONDARY_CP_KJ_KG_K);
            assertEquals(s.secondaryHeatRemovedKw(), secondary, s.secondaryHeatRemovedKw() * 0.01,
                    "secondary heat must be m_dot*cp*dT of the published readings");
            assertEquals(s.heatLoadKw(), s.secondaryHeatRemovedKw(), s.heatLoadKw() * 0.03,
                    "removed heat tracks the load while the loop is healthy");
            double primary = CduPhysics.heatFor(s.primaryFlowLitersPerMinute(),
                    s.primaryDeltaCelsius(),
                    CduPhysics.PRIMARY_DENSITY_KG_M3, CduPhysics.PRIMARY_CP_KJ_KG_K);
            assertEquals(s.primaryHeatRemovedKw(), primary, s.primaryHeatRemovedKw() * 0.01);
            assertTrue(s.primaryHeatRemovedKw() >= s.secondaryHeatRemovedKw(),
                    "facility side also carries pump energy");
            assertEquals(s.secondarySupplyCelsius() + s.secondaryDeltaCelsius(),
                    s.secondaryReturnCelsius(), 0.001);
            assertEquals(s.secondaryReturnKpa() + s.secondaryDeltaKpa(),
                    s.secondarySupplyKpa(), 0.001);
        }
    }

    @Test
    void energyBalanceHoldsWithSensorNoise() {
        CduPhysics physics = new CduPhysics(SimulatorConfig.builder().seed(7).build());
        for (int i = 0; i < 50; i++) {
            physics.advance(Duration.ofSeconds(30));
            PhysicsSnapshot s = physics.snapshot();
            double computed = CduPhysics.heatFor(s.secondaryFlowLitersPerMinute(),
                    s.secondaryDeltaCelsius(),
                    CduPhysics.SECONDARY_DENSITY_KG_M3, CduPhysics.SECONDARY_CP_KJ_KG_K);
            assertEquals(s.secondaryHeatRemovedKw(), computed, s.secondaryHeatRemovedKw() * 0.02);
        }
    }

    @Test
    void sameSeedSameRun() {
        CduPhysics a = new CduPhysics(SimulatorConfig.builder().seed(99).build());
        CduPhysics b = new CduPhysics(SimulatorConfig.builder().seed(99).build());
        a.setSineProfile(200, Duration.ofHours(1));
        b.setSineProfile(200, Duration.ofHours(1));
        for (int i = 0; i < 20; i++) {
            a.advance(Duration.ofMinutes(3));
            b.advance(Duration.ofMinutes(3));
        }
        assertEquals(a.snapshot(), b.snapshot());
    }

    @Test
    void supplyTemperatureLagsTowardSetpoint() {
        CduPhysics physics = physics();
        physics.setSupplySetpointCelsius(28.0);
        physics.advance(Duration.ofSeconds(30));
        double early = physics.snapshot().secondarySupplyCelsius();
        assertTrue(early < 32.0 && early > 29.0,
                "first-order lag, not a teleport: " + early);
        physics.advance(Duration.ofMinutes(15));
        assertEquals(28.0, physics.snapshot().secondarySupplyCelsius(), 0.15);
    }

    @Test
    void loadStepWidensDeltaTAndPrimaryFlowFollows() {
        CduPhysics physics = physics();
        double primaryBefore = physics.snapshot().primaryFlowLitersPerMinute();
        physics.setHeatLoadKw(600);
        physics.advance(Duration.ofMinutes(5));
        PhysicsSnapshot s = physics.snapshot();
        assertEquals(600, s.secondaryHeatRemovedKw(), 15);
        assertTrue(s.secondaryDeltaCelsius() < 7.0, "half load, half delta-T at same flow");
        assertTrue(s.primaryFlowLitersPerMinute() < primaryBefore * 0.7,
                "facility valve closes down");
        assertEquals(32.0, s.secondarySupplyCelsius(), 0.3, "supply still regulated");
    }

    @Test
    void sineProfileMovesTheLoad() {
        CduPhysics physics = physics();
        physics.setSineProfile(300, Duration.ofHours(4));
        physics.advance(Duration.ofHours(1)); // quarter period: peak
        assertEquals(1480, physics.snapshot().heatLoadKw(), 5);
        physics.advance(Duration.ofHours(2)); // trough
        assertEquals(880, physics.snapshot().heatLoadKw(), 5);
    }

    @Test
    void overloadLosesSupplyTemperature() {
        CduPhysics physics = physics();
        physics.setHeatLoadKw(1900); // past 1500 kW capacity
        physics.advance(Duration.ofMinutes(20));
        assertTrue(physics.snapshot().secondarySupplyCelsius() > 34.5,
                "a CDU past capacity cannot hold setpoint");
    }

    @Test
    void pumpFailureDipsFlowThenSpareRecovers() {
        CduPhysics physics = physics();
        physics.failPump(1);
        physics.advance(Duration.ofSeconds(4));
        PhysicsSnapshot dipped = physics.snapshot();
        assertTrue(dipped.secondaryFlowLitersPerMinute() < 500,
                "flow collapses before failover: " + dipped.secondaryFlowLitersPerMinute());
        assertTrue(dipped.pump(1).failed());
        physics.advance(Duration.ofSeconds(60));
        PhysicsSnapshot recovered = physics.snapshot();
        assertEquals(1472, recovered.secondaryFlowLitersPerMinute(), 60,
                "spare pump back at duty flow");
        assertTrue(recovered.pump(2).running());
        assertFalse(recovered.pump(2).standby());
    }

    @Test
    void stalledLoopRemovesAlmostNothing() {
        CduPhysics physics = new CduPhysics(
                SimulatorConfig.builder().noisePercent(0).pumpCount(1).build());
        physics.failPump(1);
        physics.advance(Duration.ofMinutes(2));
        PhysicsSnapshot s = physics.snapshot();
        assertTrue(s.secondaryFlowLitersPerMinute() < 20);
        assertTrue(s.secondaryHeatRemovedKw() < s.heatLoadKw() * 0.2,
                "heat removed is honest about a stalled loop, not the load");
        assertTrue(s.secondarySupplyCelsius() > 32.5, "supply temperature climbs");
    }

    @Test
    void filterFoulsAndReservoirDriftsOverWeeks() {
        CduPhysics physics = physics();
        double filterBefore = physics.snapshot().filterDeltaKpa();
        physics.advance(Duration.ofDays(30));
        PhysicsSnapshot s = physics.snapshot();
        assertTrue(s.filterDeltaKpa() > filterBefore + 10,
                "filter delta-P creeps: " + filterBefore + " -> " + s.filterDeltaKpa());
        assertTrue(s.reservoirLevelPercent() < 72.0 && s.reservoirLevelPercent() > 60.0);
        assertTrue(s.filterServiceHours() > 2210 + 700);
        assertTrue(s.energyKwh() > 198420.5);
    }

    @Test
    void leakDrainsTheReservoir() {
        CduPhysics physics = physics();
        physics.setLeakActive(true);
        physics.advance(Duration.ofHours(5));
        assertEquals(62.0, physics.snapshot().reservoirLevelPercent(), 0.5);
    }

    @Test
    void flowSetpointDrivesPumpSpeed() {
        CduPhysics physics = physics();
        physics.setFlowSetpointLitersPerMinute(900);
        physics.advance(Duration.ofMinutes(2));
        PhysicsSnapshot s = physics.snapshot();
        assertEquals(900, s.secondaryFlowLitersPerMinute(), 25);
        assertTrue(s.pump(1).speedPercent() < 55);
        assertTrue(s.secondaryDeltaKpa() < 120, "delta-P follows flow squared");
    }
}
