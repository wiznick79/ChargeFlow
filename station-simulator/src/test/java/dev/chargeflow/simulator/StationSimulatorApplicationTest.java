package dev.chargeflow.simulator;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(properties = "chargeflow.simulator.enabled=false")
class StationSimulatorApplicationTest {

    @Test
    void contextLoads() {
    }
}
