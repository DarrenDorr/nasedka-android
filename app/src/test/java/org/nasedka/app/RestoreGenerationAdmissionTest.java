package org.nasedka.app;

import org.junit.Test;
import java.util.UUID;
import static org.junit.Assert.*;

public class RestoreGenerationAdmissionTest {
    private static final UUID A=UUID.fromString("00000000-0000-4000-8000-000000000001");
    private static final UUID B=UUID.fromString("00000000-0000-4000-8000-000000000002");
    private DataAccessCoordinator ready(){
        DataAccessCoordinator c=new DataAccessCoordinator();
        try(DataAccessCoordinator.Lease l=c.claim(c.tryReserve(DataAccessCoordinator.Work.RECOVERY))){l.finishVerified(A);}
        return c;
    }
    @Test public void stalePickerTokenCannotReserveWorkerAfterRestore(){
        DataAccessCoordinator c=ready();DataAccessCoordinator.Token token;
        try(DataAccessCoordinator.Lease l=c.tryShort()){token=l.capture();}
        try(DataAccessCoordinator.Lease l=c.claim(c.tryReserve(DataAccessCoordinator.Work.RESTORE))){l.finishVerified(B);}
        assertNull(c.tryReserve(DataAccessCoordinator.Work.RESTORE,token));
        assertNull(c.tryReserve(DataAccessCoordinator.Work.SNAPSHOT,token));
    }
    @Test public void validPickerReservationAtomicallyBlocksOtherOperations(){
        DataAccessCoordinator c=ready();DataAccessCoordinator.Token token;
        try(DataAccessCoordinator.Lease l=c.tryShort()){token=l.capture();}
        DataAccessCoordinator.Ticket ticket=c.tryReserve(DataAccessCoordinator.Work.SNAPSHOT,token);
        assertNotNull(ticket);assertNull(c.tryShort());assertNull(c.tryReserve(DataAccessCoordinator.Work.RESTORE,token));
        assertNull(c.tryReserve(DataAccessCoordinator.Work.RECOVERY,token));
        assertTrue(c.cancel(ticket));assertEquals(DataAccessCoordinator.State.READY,c.state());
    }
    @Test public void persistentActionLeasePreventsRestoreUntilRelease(){
        DataAccessCoordinator c=ready();
        DataAccessCoordinator.Admission a=c.admitGeneration(A);
        assertEquals(DataAccessCoordinator.AdmissionStatus.ADMITTED,a.status);
        try(DataAccessCoordinator.Lease l=a.lease){assertNull(c.tryReserve(DataAccessCoordinator.Work.RESTORE));l.requireOwner();}
        assertEquals(DataAccessCoordinator.AdmissionStatus.STALE,c.admitGeneration(B).status);
    }
}
