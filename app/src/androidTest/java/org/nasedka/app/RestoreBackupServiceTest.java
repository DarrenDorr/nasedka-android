package org.nasedka.app;

import android.content.Context;
import android.content.SharedPreferences;
import android.database.sqlite.SQLiteDatabase;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import org.json.*;
import org.junit.*;
import org.junit.runner.RunWith;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import static org.junit.Assert.*;

@RunWith(AndroidJUnit4.class)
public class RestoreBackupServiceTest {
    private Context context;
    private Path root,previous;
    private String prefName;
    private SharedPreferences prefs;
    private RestoreSettingsPort settings;
    private DataAccessCoordinator coordinator;
    private RestoreBackupService service;
    @Before public void setup()throws Exception{
        context=InstrumentationRegistry.getInstrumentation().getTargetContext();
        root=Files.createTempDirectory(context.getCacheDir().toPath(),"backup-service-");
        previous=root.resolve("nasedka_before_last_restore.json");
        prefName="backup_service_"+UUID.randomUUID();
        prefs=context.getSharedPreferences(prefName,Context.MODE_PRIVATE);
        assertTrue(prefs.edit().putString("unrelated","keep").commit());
        settings=new RestoreSettingsPort(prefs);coordinator=new DataAccessCoordinator();
        assertTrue(RestoreStartupGate.attempt(coordinator,new RestoreStartupFiles(context,root,settings)));
        service=new RestoreBackupService(context,root,previous,settings,coordinator);
    }
    @After public void cleanup()throws Exception{
        if(prefName!=null)context.deleteSharedPreferences(prefName);
        if(root!=null)try(java.util.stream.Stream<Path> paths=Files.walk(root)){
            for(Path p:paths.sorted(Comparator.reverseOrder()).toArray(Path[]::new))Files.deleteIfExists(p);
        }
    }
    private DataAccessCoordinator.Token token(){
        try(DataAccessCoordinator.Lease l=coordinator.tryShort()){assertNotNull(l);return l.capture();}
    }
    private DataAccessCoordinator.Ticket reserve(DataAccessCoordinator.Work work){
        DataAccessCoordinator.Ticket t=coordinator.tryReserve(work,token());assertNotNull(t);return t;
    }
    private byte[] snapshot()throws Exception{return service.snapshot(reserve(DataAccessCoordinator.Work.SNAPSHOT));}
    private static JSONObject json(byte[] bytes)throws Exception{return new JSONObject(new String(bytes,StandardCharsets.UTF_8));}
    private void seed(String name)throws Exception{
        try(DataAccessCoordinator.Lease l=coordinator.tryShort()){
            assertNotNull(l);
            try(SQLiteDatabase db=SQLiteDatabase.openDatabase(root.resolve("incuba.db").toString(),null,SQLiteDatabase.OPEN_READWRITE)){
                db.execSQL("INSERT INTO batches(id,name,species,incubator_model,eggs,duration,started_at,manual_turn,spray,target_temp) VALUES(7,?,'chicken','test',4,21,1,0,0,37.5)",new Object[]{name});
            }
            try(SQLiteDatabase db=SQLiteDatabase.openDatabase(root.resolve(FarmDb.NAME).toString(),null,SQLiteDatabase.OPEN_READWRITE)){
                db.execSQL("INSERT INTO flock(id,name,species,breed,place,since) VALUES(3,'flock','chicken','test','test',1)");
                db.execSQL("INSERT INTO incubator_transfers(batch_id,flock_id,quantity,at) VALUES(7,3,4,1)");
            }
        }
    }
    private static String batch(JSONObject obj)throws Exception{
        return obj.getJSONObject("incubation").getJSONArray("batches").getJSONObject(0).getString("name");
    }
    @Test public void fullPortableRoundTripPreservesLinksAndReissuesGeneration()throws Exception{
        seed("original");byte[] input=snapshot();UUID before=settings.generation();DataAccessCoordinator.Token stale=token();
        try(DataAccessCoordinator.Lease l=coordinator.tryShort()){
            try(SQLiteDatabase db=SQLiteDatabase.openDatabase(root.resolve("incuba.db").toString(),null,SQLiteDatabase.OPEN_READWRITE)){
                db.execSQL("UPDATE batches SET name='edited' WHERE id=7");
            }
            assertTrue(prefs.edit().putString("checks","10:00").putLong("next_alarm_at",123).commit());
        }
        RestoreBackupService.Candidate candidate=RestoreBackupService.validateInput(input);
        assertEquals(RestoreProtocol.Outcome.NEW_GENERATION,service.restore(reserve(DataAccessCoordinator.Work.RESTORE),candidate));
        assertEquals(DataAccessCoordinator.State.READY,coordinator.state());
        assertNotEquals(before,settings.generation());assertNull(coordinator.tryShort(stale));
        JSONObject restored=json(snapshot());assertEquals("original",batch(restored));
        assertEquals(4,restored.getJSONObject("farm").getJSONArray("incubator_transfers").getJSONObject(0).getInt("quantity"));
        assertEquals(11,restored.getJSONObject("farm").length());assertEquals(3,restored.getJSONObject("incubation").length());
        assertEquals("08:00,20:00",prefs.getString("checks",null));assertFalse(prefs.contains("next_alarm_at"));
        assertEquals("keep",prefs.getString("unrelated",null));
        assertEquals("edited",batch(json(Files.readAllBytes(previous))));
        assertFalse(restored.getJSONObject("settings").has(RestoreSettingsPort.GENERATION));
    }
    @Test public void snapshotReservationBlocksConcurrentMutationAndWrongKindCannotConsume()throws Exception{
        DataAccessCoordinator.Ticket t=reserve(DataAccessCoordinator.Work.SNAPSHOT);
        assertNull(coordinator.tryShort());
        try{service.restore(t,RestoreBackupService.validateInput(emptyBackup()));fail("Wrong ticket");}
        catch(IOException expected){}
        byte[] bytes=service.snapshot(t);assertEquals(DataAccessCoordinator.State.READY,coordinator.state());
        assertEquals(BackupStore.FORMAT,json(bytes).getString("format"));
        try{service.snapshot(t);fail("Reused ticket");}catch(IOException expected){}
    }
    private static byte[] emptyBackup()throws Exception{
        JSONObject inc=new JSONObject(),farm=new JSONObject();
        for(String t:BackupStore.INCUBATION)inc.put(t,new JSONArray());
        for(String t:BackupStore.FARM)farm.put(t,new JSONArray());
        return new JSONObject().put("format",BackupStore.FORMAT).put("version",1)
                .put("incuba_version",2).put("farm_version",2).put("incubation",inc).put("farm",farm)
                .put("settings",new JSONObject().put("checks","08:00").put("turns","08:00").put("sprays","08:00")
                .put("nest_checks","09:00").put("notifications",true)).toString().getBytes(StandardCharsets.UTF_8);
    }
    @Test public void inputValidationDoesNotAcquireOrMutateLiveData()throws Exception{
        UUID old=settings.generation();String hash=RestoreFileStorage.hash(root.resolve("incuba.db"));
        for(byte[] bad:new byte[][]{new byte[]{(byte)0xc3,0x28},"{}".getBytes(StandardCharsets.UTF_8),
                (new String(emptyBackup(),StandardCharsets.UTF_8)+" {}").getBytes(StandardCharsets.UTF_8)}){
            try{RestoreBackupService.validateInput(bad);fail("Invalid backup");}catch(Exception expected){}
        }
        assertEquals(DataAccessCoordinator.State.READY,coordinator.state());
        assertEquals(old,settings.generation());assertEquals(hash,RestoreFileStorage.hash(root.resolve("incuba.db")));
        assertFalse(Files.exists(previous));
    }
    @Test public void candidateCopiesInputAndIgnoresImportedGeneration()throws Exception{
        JSONObject input=json(emptyBackup());
        input.getJSONObject("settings").put(RestoreSettingsPort.GENERATION,"00000000-0000-4000-8000-000000000001");
        byte[] bytes=input.toString().getBytes(StandardCharsets.UTF_8);
        RestoreBackupService.Candidate candidate=RestoreBackupService.validateInput(bytes);
        Arrays.fill(bytes,(byte)0);
        UUID old=settings.generation();
        service.restore(reserve(DataAccessCoordinator.Work.RESTORE),candidate);
        assertNotEquals(old,settings.generation());
        assertNotEquals("00000000-0000-4000-8000-000000000001",settings.generation().toString());
    }
    @Test public void failedStagingBlocksAccessAndPreservesEvidenceThenRetryArchivesIt()throws Exception{
        seed("old");JSONObject bad=json(snapshot());
        bad.getJSONObject("farm").getJSONArray("incubator_transfers").getJSONObject(0).put("flock_id",999);
        UUID old=settings.generation();
        try{service.restore(reserve(DataAccessCoordinator.Work.RESTORE),
                RestoreBackupService.validateInput(bad.toString().getBytes(StandardCharsets.UTF_8)));fail("Invalid relation");}
        catch(IllegalArgumentException|IOException expected){}
        assertEquals(DataAccessCoordinator.State.RECOVERY_REQUIRED,coordinator.state());assertNull(coordinator.tryShort());
        Path work=root.resolve(RestoreFileStorage.WORK);
        assertTrue(Files.isRegularFile(work.resolve(RestoreFileStorage.INCOMING_INC)));
        assertEquals(RestoreProtocol.Phase.NONE,new RestoreFileStorage(root,settings,null).readPhase());
        String retained=RestoreFileStorage.hash(work.resolve(RestoreFileStorage.INCOMING_INC));
        assertTrue(RestoreStartupGate.attempt(coordinator,new RestoreStartupFiles(context,root,settings)));
        assertEquals(old,settings.generation());assertEquals("old",batch(json(snapshot())));
        service.restore(reserve(DataAccessCoordinator.Work.RESTORE),RestoreBackupService.validateInput(emptyBackup()));
        try(DirectoryStream<Path> dirs=Files.newDirectoryStream(root,"restore-v2-preserved-*")){
            Iterator<Path> it=dirs.iterator();assertTrue(it.hasNext());
            assertEquals(retained,RestoreFileStorage.hash(it.next().resolve(RestoreFileStorage.INCOMING_INC)));assertFalse(it.hasNext());
        }
    }

    @Test public void corruptLiveSnapshotFailsClosedAndRetainsFile()throws Exception{
        Path live=root.resolve("incuba.db");
        byte[] bad=new byte[4096];Arrays.fill(bad,(byte)0x5a);Files.write(live,bad);
        DataAccessCoordinator.Token old=token();
        try{snapshot();fail("Corrupt live database accepted");}catch(Exception expected){}
        assertEquals(DataAccessCoordinator.State.RECOVERY_REQUIRED,coordinator.state());
        assertNull(coordinator.tryShort());assertNull(coordinator.tryShort(old));
        assertArrayEquals(bad,Files.readAllBytes(live));
        assertFalse(Files.exists(previous));
    }

    // API35 CI: actual system ContentProvider, not a mock stream or a file URI.
    // Keep the synthetic download pending and remove it even on failure.
    private android.net.Uri pendingDocument()throws Exception{
        android.content.ContentValues values=new android.content.ContentValues();
        values.put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME,"nasedka-test-"+UUID.randomUUID()+".json");
        values.put(android.provider.MediaStore.MediaColumns.MIME_TYPE,"application/json");
        values.put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH,android.os.Environment.DIRECTORY_DOWNLOADS+"/NasedkaTests");
        values.put(android.provider.MediaStore.MediaColumns.IS_PENDING,1);
        android.net.Uri uri=context.getContentResolver().insert(
                android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,values);
        assertNotNull(uri);return uri;
    }
    @Test public void realContentProviderRoundTripUsesProductionDocumentService()throws Exception{
        seed("provider original");android.net.Uri uri=pendingDocument();
        android.content.ContentResolver resolver=context.getContentResolver();
        try{
            DataAccessCoordinator.Token original=token();
            BackupDocuments.exportBackup(resolver,uri,coordinator,service,original);
            byte[] exported=BackupDocuments.read(resolver,uri);
            assertEquals("provider original",batch(json(exported)));
            try(DataAccessCoordinator.Lease l=coordinator.tryShort();
                SQLiteDatabase db=SQLiteDatabase.openDatabase(root.resolve("incuba.db").toString(),null,SQLiteDatabase.OPEN_READWRITE)){
                assertNotNull(l);db.execSQL("UPDATE batches SET name='provider edited' WHERE id=7");
            }
            UUID before=settings.generation();
            assertEquals(RestoreProtocol.Outcome.NEW_GENERATION,BackupDocuments.importBackup(resolver,uri,coordinator,service,original));
            assertNotEquals(before,settings.generation());
            assertEquals("provider original",batch(json(snapshot())));
            assertEquals("provider edited",batch(json(Files.readAllBytes(previous))));
            assertNull(coordinator.tryShort(original));
            assertArrayEquals(exported,BackupDocuments.read(resolver,uri));
        }finally{resolver.delete(uri,null,null);}
    }
    @Test public void staleDocumentSelectionCannotOverwriteProviderOrRestoreData()throws Exception{
        seed("stable");android.net.Uri uri=pendingDocument();
        android.content.ContentResolver resolver=context.getContentResolver();
        try{
            DataAccessCoordinator.Token old=token();
            BackupDocuments.exportBackup(resolver,uri,coordinator,service,old);
            byte[] preserved=BackupDocuments.read(resolver,uri);
            BackupDocuments.importBackup(resolver,uri,coordinator,service,old);
            UUID current=settings.generation();
            String hash=RestoreFileStorage.hash(root.resolve("incuba.db"));
            try{BackupDocuments.exportBackup(resolver,uri,coordinator,service,old);fail("Stale export");}
            catch(IOException expected){}
            try{BackupDocuments.importBackup(resolver,uri,coordinator,service,old);fail("Stale import");}
            catch(IOException expected){}
            assertArrayEquals(preserved,BackupDocuments.read(resolver,uri));
            assertEquals(hash,RestoreFileStorage.hash(root.resolve("incuba.db")));
            assertEquals(current,settings.generation());assertEquals(DataAccessCoordinator.State.READY,coordinator.state());
        }finally{resolver.delete(uri,null,null);}
    }
    @Test public void realProviderExportRejectsForeignThreadMutationDuringReservation()throws Exception{
        seed("concurrent");android.net.Uri uri=pendingDocument();
        android.content.ContentResolver resolver=context.getContentResolver();
        java.util.concurrent.ExecutorService worker=java.util.concurrent.Executors.newSingleThreadExecutor();
        DataAccessCoordinator.Token old=token();
        DataAccessCoordinator.Ticket reserved=reserve(DataAccessCoordinator.Work.SNAPSHOT);
        try{
            java.util.concurrent.Future<Boolean> denied=worker.submit(()->{
                try(DataAccessCoordinator.Lease l=coordinator.tryShort()){return l==null;}
            });
            assertTrue(denied.get(5,java.util.concurrent.TimeUnit.SECONDS));
            byte[] captured=worker.submit(()->service.snapshot(reserved)).get(15,java.util.concurrent.TimeUnit.SECONDS);
            assertEquals(DataAccessCoordinator.State.READY,coordinator.state());
            try(DataAccessCoordinator.Lease l=coordinator.tryShort(old);
                SQLiteDatabase db=SQLiteDatabase.openDatabase(root.resolve("incuba.db").toString(),null,SQLiteDatabase.OPEN_READWRITE)){
                assertNotNull(l);db.execSQL("UPDATE batches SET name='after capture' WHERE id=7");
            }
            BackupDocuments.write(resolver,uri,captured);
            assertEquals("concurrent",batch(json(BackupDocuments.read(resolver,uri))));
            assertEquals("after capture",batch(json(snapshot())));
        }finally{
            coordinator.cancel(reserved);worker.shutdownNow();
            try{assertTrue(worker.awaitTermination(15,java.util.concurrent.TimeUnit.SECONDS));}
            finally{resolver.delete(uri,null,null);}
        }
    }
}
