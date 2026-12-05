package org.nasedka.app;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import org.junit.Test;
import org.junit.runner.RunWith;
import java.util.UUID;
import static org.junit.Assert.*;
import static org.nasedka.app.DataAccessCoordinator.AdmissionStatus.*;
import static org.nasedka.app.RestoreGenerationIntent.Kind.*;

@RunWith(AndroidJUnit4.class)
public class RestoreGenerationIntentTest {
    private static final UUID A=UUID.fromString("00000000-0000-4000-8000-000000000001");
    private static final UUID B=UUID.fromString("00000000-0000-4000-8000-000000000002");
    private Context context(){return InstrumentationRegistry.getInstrumentation().getTargetContext();}
    private DataAccessCoordinator ready(){
        DataAccessCoordinator c=new DataAccessCoordinator();
        try(DataAccessCoordinator.Lease l=c.claim(c.tryReserve(DataAccessCoordinator.Work.RECOVERY))){l.finishVerified(A);}
        return c;
    }
    private Intent action(){return new Intent(context(),ReminderReceiver.class).setAction(ReminderReceiver.ACTION_DONE);}
    private Intent stamped(DataAccessCoordinator c,String subject){
        Intent i=action();
        try(DataAccessCoordinator.Lease l=c.tryShort()){RestoreGenerationIntent.stamp(i,l,DONE,subject);}
        return i;
    }
    private void replace(DataAccessCoordinator c){
        try(DataAccessCoordinator.Lease l=c.claim(c.tryReserve(DataAccessCoordinator.Work.RESTORE))){l.finishVerified(B);}
    }
    @Test public void realPendingIntentIdentityChangesAcrossGenerations(){
        DataAccessCoordinator c=ready();Intent old=stamped(c,"batch/7:turn");
        replace(c);Intent next=stamped(c,"batch/7:turn");
        assertFalse(old.filterEquals(next));
        PendingIntent x=PendingIntent.getBroadcast(context(),9182,old,PendingIntent.FLAG_UPDATE_CURRENT|PendingIntent.FLAG_IMMUTABLE);
        PendingIntent y=PendingIntent.getBroadcast(context(),9182,next,PendingIntent.FLAG_UPDATE_CURRENT|PendingIntent.FLAG_IMMUTABLE);
        try{assertNotEquals(x,y);}finally{x.cancel();y.cancel();}
    }
    @Test public void staleVersionedActionAndReusedIdRejected(){
        DataAccessCoordinator c=ready();Intent old=stamped(c,"batch/7:turn");
        replace(c);
        assertEquals(STALE,RestoreGenerationIntent.admit(c,old,DONE,"batch/7:turn").status);
        Intent next=stamped(c,"batch/7:turn");
        DataAccessCoordinator.Admission admission=RestoreGenerationIntent.admit(c,next,DONE,"batch/7:turn");
        assertEquals(ADMITTED,admission.status);
        try(DataAccessCoordinator.Lease l=admission.lease){l.requireOwner();assertEquals(B,l.capture().generation());}
    }
    @Test public void unversionedMalformedOrMismatchedActionsRejected(){
        DataAccessCoordinator c=ready();Intent i=stamped(c,"batch/7:turn");
        assertNull(RestoreGenerationIntent.parse(i,SNOOZE,"batch/7:turn"));
        assertNull(RestoreGenerationIntent.parse(i,DONE,"batch/8:turn"));
        assertNull(RestoreGenerationIntent.parse(action().setData(Uri.parse("incuba://action/old")),DONE,"batch/7:turn"));
        Intent changed=new Intent(i).setData(Uri.parse(i.getData().toString()+"?extra=1"));
        assertEquals(STALE,RestoreGenerationIntent.admit(c,changed,DONE,"batch/7:turn").status);
        assertEquals(DataAccessCoordinator.State.READY,c.state());
    }
    @Test public void busyAndBlockedActionsNeverReceiveLease(){
        DataAccessCoordinator c=ready();Intent i=stamped(c,"batch/7:turn");
        DataAccessCoordinator.Ticket t=c.tryReserve(DataAccessCoordinator.Work.RESTORE);
        DataAccessCoordinator.Admission busy=RestoreGenerationIntent.admit(c,i,DONE,"batch/7:turn");
        assertEquals(BUSY,busy.status);assertNull(busy.lease);
        try(DataAccessCoordinator.Lease l=c.claim(t)){}
        DataAccessCoordinator.Admission blocked=RestoreGenerationIntent.admit(c,i,DONE,"batch/7:turn");
        assertEquals(BLOCKED,blocked.status);assertNull(blocked.lease);
    }
    @Test public void allActionKindsHaveDistinctCanonicalIdentities(){
        String subject="партия/7 ?#%";
        SetCheck(RestoreGenerationIntent.Kind.values(),subject);
    }
    private void SetCheck(RestoreGenerationIntent.Kind[] kinds,String subject){
        java.util.Set<Uri> ids=new java.util.HashSet<>();
        for(RestoreGenerationIntent.Kind kind:kinds){
            Uri id=RestoreGenerationIntent.identity(A,kind,subject);
            assertTrue(ids.add(id));assertEquals(A,RestoreGenerationIntent.parse(action().setData(id),kind,subject));
        }
    }
}
