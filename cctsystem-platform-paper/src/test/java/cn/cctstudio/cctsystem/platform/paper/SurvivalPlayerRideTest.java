package cn.cctstudio.cctsystem.platform.paper;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class SurvivalPlayerRideTest {
    @Test void requireEmptyMainHandAndSneak() {
        assertTrue(SurvivalPlayerRide.eligible(true,true,true,false));
        assertFalse(SurvivalPlayerRide.eligible(false,true,true,false));
        assertFalse(SurvivalPlayerRide.eligible(true,false,true,false));
        assertFalse(SurvivalPlayerRide.eligible(true,true,false,false));
        assertFalse(SurvivalPlayerRide.eligible(true,true,true,true));
    }
}
