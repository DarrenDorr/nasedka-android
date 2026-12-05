package org.nasedka.app;
import org.junit.Test;
import static org.junit.Assert.*;

public class RestoreAlarmClockPolicyTest {
    @Test public void normalWatermarkIsPreserved(){
        assertEquals(1000L,AlarmClockPolicy.normalize(1000L,2000L));
        assertEquals(2000L,AlarmClockPolicy.normalize(2000L,2000L));
    }
    @Test public void futureWatermarkDoesNotSuppressNewSchedule(){
        assertEquals(0L,AlarmClockPolicy.normalize(5000L,2000L));
        assertEquals(2500L,AlarmClockPolicy.normalize(2500L,3000L));
    }
    @Test public void invalidNegativeWatermarkIsReset(){
        assertEquals(0L,AlarmClockPolicy.normalize(-1L,2000L));
        assertEquals(0L,AlarmClockPolicy.normalize(0L,2000L));
    }
}
