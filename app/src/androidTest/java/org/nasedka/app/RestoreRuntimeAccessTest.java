package org.nasedka.app;

import android.content.Context;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import org.junit.Test;
import org.junit.runner.RunWith;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class RestoreRuntimeAccessTest {
    private Context context(){return InstrumentationRegistry.getInstrumentation().getTargetContext();}
    @Test public void directLiveHelperAndPrefsAccessWithoutLeaseIsRejected(){
        try(Db db=new Db(context())){
            try{db.getReadableDatabase();fail("Unguarded incubation");}catch(IllegalStateException expected){}
        }
        try(FarmDb db=new FarmDb(context())){
            try{db.getWritableDatabase();fail("Unguarded farm");}catch(IllegalStateException expected){}
        }
        try{Prefs.get(context());fail("Unguarded preferences");}catch(IllegalStateException expected){}
    }
    @Test public void realApplicationStartupAdmitsBothHelpersUnderOneOperation()throws Exception{
        // Test uses the CI application's own fresh private databases; no mutation
        // of business records and no reset of existing data.
        long deadline=android.os.SystemClock.elapsedRealtime()+15000;
        DataAccessCoordinator.Lease lease=null;
        while(android.os.SystemClock.elapsedRealtime()<deadline){
            lease=NasedkaRuntime.ACCESS.tryShort();if(lease!=null)break;
            if(NasedkaRuntime.ACCESS.state()==DataAccessCoordinator.State.RECOVERY_REQUIRED)
                fail("Application startup recovery required");
            Thread.sleep(50);
        }
        assertNotNull("Application did not admit a logical operation",lease);
        try(DataAccessCoordinator.Lease operation=lease;Db inc=new Db(context());FarmDb farm=new FarmDb(context())){
            assertEquals(2,inc.getReadableDatabase().getVersion());
            assertEquals(2,farm.getReadableDatabase().getVersion());
            assertEquals(operation.capture().generation().toString(),Prefs.get(context()).getString("data_generation",null));
            assertNull(NasedkaRuntime.ACCESS.tryReserve(DataAccessCoordinator.Work.RESTORE));
        }
    }
}
