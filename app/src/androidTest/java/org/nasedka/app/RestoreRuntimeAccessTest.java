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

    private DataAccessCoordinator.Lease awaitLease()throws Exception{
        long deadline=android.os.SystemClock.elapsedRealtime()+15000;
        do{
            DataAccessCoordinator.Lease l=NasedkaRuntime.ACCESS.tryShort();
            if(l!=null)return l;
            if(NasedkaRuntime.ACCESS.state()==DataAccessCoordinator.State.RECOVERY_REQUIRED)
                fail("Application recovery required");
            Thread.sleep(50);
        }while(android.os.SystemClock.elapsedRealtime()<deadline);
        throw new AssertionError("No application admission");
    }
    private DataAccessCoordinator.Ticket reserveSnapshot()throws Exception{
        long deadline=android.os.SystemClock.elapsedRealtime()+15000;
        do{
            DataAccessCoordinator.Ticket t=NasedkaRuntime.ACCESS.tryReserve(DataAccessCoordinator.Work.SNAPSHOT);
            if(t!=null)return t;
            if(NasedkaRuntime.ACCESS.state()==DataAccessCoordinator.State.RECOVERY_REQUIRED)
                fail("Application recovery required");
            Thread.sleep(50);
        }while(android.os.SystemClock.elapsedRealtime()<deadline);
        throw new AssertionError("Snapshot reservation unavailable");
    }
    @Test public void actualApplicationSnapshotUsesSharedCoordinatorAndPublicFormat()throws Exception{
        DataAccessCoordinator.Ticket t=reserveSnapshot();
        try{
            byte[] bytes=NasedkaRuntime.backup().snapshot(t);
            org.json.JSONObject json=new org.json.JSONObject(new String(bytes,java.nio.charset.StandardCharsets.UTF_8));
            assertEquals(BackupStore.FORMAT,json.getString("format"));
            assertEquals(3,json.getJSONObject("incubation").length());
            assertEquals(11,json.getJSONObject("farm").length());
            assertFalse(json.getJSONObject("settings").has(RestoreSettingsPort.GENERATION));
        }finally{NasedkaRuntime.ACCESS.cancel(t);}
        try(DataAccessCoordinator.Lease l=awaitLease()){assertNotNull(l.capture());}
    }

    private static boolean containsText(android.view.View view,String text){
        if(view instanceof android.widget.TextView&&text.contentEquals(((android.widget.TextView)view).getText()))return true;
        if(view instanceof android.view.ViewGroup){
            android.view.ViewGroup group=(android.view.ViewGroup)view;
            for(int i=0;i<group.getChildCount();i++)if(containsText(group.getChildAt(i),text))return true;
        }
        return false;
    }
    @Test public void actualActivityBlocksDuringSnapshotThenRestoresNavigation()throws Exception{
        android.app.Instrumentation ins=InstrumentationRegistry.getInstrumentation();
        DataAccessCoordinator.Ticket ticket=reserveSnapshot();android.app.Activity activity=null;
        try{
            android.content.Intent intent=new android.content.Intent(context(),MainActivity.class)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            activity=ins.startActivitySync(intent);
            final android.app.Activity screen=activity;
            ins.runOnMainSync(()->{
                assertTrue(containsText(screen.getWindow().getDecorView(),"Проверка данных"));
                assertFalse(containsText(screen.getWindow().getDecorView(),"Настройки"));
            });
            assertTrue(NasedkaRuntime.ACCESS.cancel(ticket));
            long deadline=android.os.SystemClock.elapsedRealtime()+10000;
            java.util.concurrent.atomic.AtomicBoolean visible=new java.util.concurrent.atomic.AtomicBoolean();
            do{
                ins.runOnMainSync(()->visible.set(containsText(screen.getWindow().getDecorView(),"Настройки")));
                if(visible.get())break;
                Thread.sleep(100);
            }while(android.os.SystemClock.elapsedRealtime()<deadline);
            assertTrue("Main navigation did not return after release",visible.get());
        }finally{
            NasedkaRuntime.ACCESS.cancel(ticket);
            if(activity!=null){final android.app.Activity screen=activity;ins.runOnMainSync(screen::finish);}
        }
    }
    @Test public void staleAndUnversionedDiagnosticReceiverCannotChangeWatermark()throws Exception{
        long fired,expected;java.util.UUID old;
        try(DataAccessCoordinator.Lease l=awaitLease()){
            fired=Prefs.get(context()).getLong("diagnostic_test_fired_at",0);
            expected=Prefs.get(context()).getLong("diagnostic_test_expected_at",0);
            do{old=java.util.UUID.randomUUID();}while(old.equals(l.capture().generation()));
        }
        long at=System.currentTimeMillis()-1000;
        android.content.Intent stale=new android.content.Intent(context(),ReminderReceiver.class)
                .setAction(ReminderReceiver.ACTION_TEST).putExtra("scheduled_at",at)
                .setData(RestoreGenerationIntent.identity(old,RestoreGenerationIntent.Kind.DIAGNOSTIC,Long.toString(at)));
        android.content.Intent unversioned=new android.content.Intent(stale).setData(android.net.Uri.parse("incuba://diagnostic/test"));
        InstrumentationRegistry.getInstrumentation().runOnMainSync(()->{
            ReminderReceiver receiver=new ReminderReceiver();
            receiver.onReceive(context(),stale);receiver.onReceive(context(),unversioned);
        });
        try(DataAccessCoordinator.Lease l=awaitLease()){
            assertEquals(fired,Prefs.get(context()).getLong("diagnostic_test_fired_at",0));
            assertEquals(expected,Prefs.get(context()).getLong("diagnostic_test_expected_at",0));
        }
    }
    @Test public void csvCaptureRequiresLeaseAndPreservesUtf8AndQuotedFields()throws Exception{
        java.nio.file.Path root=java.nio.file.Files.createTempDirectory(context().getCacheDir().toPath(),"csv-runtime-");
        // Direct SQLiteOpenHelper path and both historical context open overloads
        // are explicitly redirected to an isolated directory; no user records.
        Context isolated=new android.content.ContextWrapper(context()){
            @Override public java.io.File getDatabasePath(String name){return root.resolve(name).toFile();}
            @Override public android.database.sqlite.SQLiteDatabase openOrCreateDatabase(String name,int mode,
                    android.database.sqlite.SQLiteDatabase.CursorFactory factory){
                return android.database.sqlite.SQLiteDatabase.openOrCreateDatabase(getDatabasePath(name),factory);
            }
            @Override public android.database.sqlite.SQLiteDatabase openOrCreateDatabase(String name,int mode,
                    android.database.sqlite.SQLiteDatabase.CursorFactory factory,android.database.DatabaseErrorHandler handler){
                return android.database.sqlite.SQLiteDatabase.openDatabase(getDatabasePath(name).getPath(),factory,
                        android.database.sqlite.SQLiteDatabase.CREATE_IF_NECESSARY,handler);
            }
        };
        try{
            try{CsvExport.capture(isolated,7);fail("CSV bypassed guard");}catch(IllegalStateException expected){}
            try(DataAccessCoordinator.Lease l=awaitLease()){
                try(Db db=new Db(isolated)){
                    db.getWritableDatabase().execSQL("INSERT INTO batches(id,name,species,incubator_model,eggs,duration,started_at,manual_turn,spray,target_temp) VALUES(7,?,'chicken','test',4,21,1,0,0,37.5)",
                            new Object[]{"Куры; \"опыт\""});
                    db.record(7,37.5,55.0,"Проверка");
                }
                byte[] csv=CsvExport.capture(isolated,7);
                assertArrayEquals(new byte[]{(byte)0xef,(byte)0xbb,(byte)0xbf},java.util.Arrays.copyOf(csv,3));
                String text=new String(csv,3,csv.length-3,java.nio.charset.StandardCharsets.UTF_8);
                assertTrue(text.startsWith("sep=;\r\n"));
                assertTrue(text.contains("\"Куры; \"\"опыт\"\"\""));
                assertTrue(text.contains("Проверка"));
            }
        }finally{
            try(java.util.stream.Stream<java.nio.file.Path> paths=java.nio.file.Files.walk(root)){
                for(java.nio.file.Path path:paths.sorted(java.util.Comparator.reverseOrder()).toArray(java.nio.file.Path[]::new))
                    java.nio.file.Files.deleteIfExists(path);
            }
        }
    }
}
