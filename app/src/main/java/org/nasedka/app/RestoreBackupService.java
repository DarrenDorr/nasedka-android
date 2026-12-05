package org.nasedka.app;

import android.content.Context;
import android.database.sqlite.SQLiteDatabase;
import org.json.JSONObject;
import org.json.JSONTokener;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.charset.CodingErrorAction;
import java.nio.file.*;
import java.util.*;
import static org.nasedka.app.RestoreFileStorage.*;

/**
 * Joint backup service; runtime entrypoints share the application coordinator.
 * All paths are private caller-provided paths. Caller must close every handle
 * before relinquishing a logical operation; no SAF or network under a lease.
 */
final class RestoreBackupService {
    private static final int LIMIT=24*1024*1024;
    private static final int FLAGS=SQLiteDatabase.NO_LOCALIZED_COLLATORS;
    private final Context context;
    private final Path root,work,previous,inc,farm;
    private final RestoreSettingsPort settings;
    private final DataAccessCoordinator coordinator;
    private final RestoreStartupFiles startup;

    RestoreBackupService(Context context,Path root,Path privatePrevious,
                         RestoreSettingsPort settings,DataAccessCoordinator coordinator)throws IOException{
        this.context=Objects.requireNonNull(context);
        this.root=root.toAbsolutePath().normalize();directory(this.root);
        this.previous=privatePrevious.toAbsolutePath().normalize();
        directory(previous.getParent());
        if(!"nasedka_before_last_restore.json".equals(previous.getFileName().toString()))
            throw new IOException("Unexpected previous snapshot path");
        this.work=this.root.resolve(WORK);this.inc=this.root.resolve("incuba.db");this.farm=this.root.resolve(FarmDb.NAME);
        this.settings=Objects.requireNonNull(settings);this.coordinator=Objects.requireNonNull(coordinator);
        startup=new RestoreStartupFiles(context,this.root,settings);
    }

    /** Bounded, defensively copied validated input, no live access. */
    static final class Candidate {
        private final byte[] bytes;
        private Candidate(byte[] bytes){this.bytes=bytes;}
    }
    static Candidate validateInput(byte[] input)throws Exception{
        if(input==null||input.length==0||input.length>LIMIT)throw new IOException("Invalid backup size");
        byte[] copy=input.clone();
        decode(copy);
        return new Candidate(copy);
    }
    private static JSONObject decode(byte[] bytes)throws Exception{
        String json=StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString();
        JSONTokener parser=new JSONTokener(json);
        Object value=parser.nextValue();
        if(!(value instanceof JSONObject)||parser.nextClean()!=0)throw new IOException("Invalid backup object");
        JSONObject object=(JSONObject)value;BackupStore.validate(object);
        return object;
    }

    /** Capture immutable bytes under an already reserved SNAPSHOT; SAF later. */
    byte[] snapshot(DataAccessCoordinator.Ticket ticket)throws Exception{
        try(DataAccessCoordinator.Lease lease=coordinator.claim(ticket,DataAccessCoordinator.Work.SNAPSHOT)){
            if(lease==null)throw new IOException("Snapshot reservation unavailable");
            try{return capture(lease);}
            catch(Exception failure){
                // Conservative: cannot distinguish every integrity/I/O error
                // from a recoverable export limit. Revalidate before ordinary access.
                lease.requireRecovery();throw failure;
            }
        }
    }
    private RestoreStartupGate.Inspection resolved()throws IOException{
        RestoreStartupGate.Inspection i=startup.inspect();
        if(i.phase!=RestoreProtocol.Phase.NONE||i.legacyMarker||i.unclassifiedLegacyRemnants||!i.pair())
            throw new IOException("Unresolved database state");
        if(settings.generation()==null)throw new IOException("Missing persistent generation");
        return i;
    }
    private byte[] capture(DataAccessCoordinator.Lease lease)throws Exception{
        lease.requireOwner();resolved();
        if(RestoreSchemaMigration.inspect(context,inc,true)!=2||RestoreSchemaMigration.inspect(context,farm,false)!=2)
            throw new IOException("Expected current schemas");
        RestoreLegacyRecovery.validatePair(inc,farm);
        JSONObject object=new JSONObject().put("format",BackupStore.FORMAT)
                .put("version",BackupStore.VERSION).put("created",System.currentTimeMillis())
                .put("incuba_version",2).put("farm_version",2);
        try(SQLiteDatabase i=openRead(inc);SQLiteDatabase f=openRead(farm)){
            object.put("incubation",BackupStore.all(i,BackupStore.INCUBATION));
            object.put("farm",BackupStore.all(f,BackupStore.FARM));
        }
        JSONObject prefs=new JSONObject(settings.portableSettings());
        object.put("settings",prefs);BackupStore.validate(object);
        byte[] bytes=object.toString().getBytes(StandardCharsets.UTF_8);
        if(bytes.length>LIMIT)throw new IOException("Backup exceeds 24 MiB");
        return bytes;
    }
    private static SQLiteDatabase openRead(Path file){
        return SQLiteDatabase.openDatabase(file.toString(),null,SQLiteDatabase.OPEN_READONLY|FLAGS,
                RestoreSqlitePreparation.PRESERVE_CORRUPTION);
    }

    /** Only a RESTORE ticket permits a live replacement. Any exception after
     * claiming leaves RECOVERY_REQUIRED; startup must resolve before access. */
    RestoreProtocol.Outcome restore(DataAccessCoordinator.Ticket ticket,Candidate candidate)throws Exception{
        if(candidate==null)throw new IOException("Validated backup required");
        try(DataAccessCoordinator.Lease lease=coordinator.claim(ticket,DataAccessCoordinator.Work.RESTORE)){
            if(lease==null)throw new IOException("Restore reservation unavailable");
            JSONObject input=decode(candidate.bytes);
            byte[] before=capture(lease);
            UUID old=settings.generation();
            // Retain a private portable backup atomically before live replacement.
            writeDurable(previous,before);
            prepareWorkspace();
            JSONObject prefs=input.getJSONObject("settings");
            Map<String,Object> values=new HashMap<>();
            for(String key:new String[]{"checks","turns","sprays","nest_checks","notifications"})
                values.put(key,prefs.get(key));
            byte[] target=RestoreSettingsPort.target(values,old);
            stage(work.resolve(INCOMING_INC),input.getJSONObject("incubation"),true);
            stage(work.resolve(INCOMING_FARM),input.getJSONObject("farm"),false);
            RestoreLegacyRecovery.validatePair(work.resolve(INCOMING_INC),work.resolve(INCOMING_FARM));
            RestoreFileStorage adapter=new RestoreFileStorage(root,settings,target);
            RestoreProtocol.Outcome outcome=new RestoreProtocol(adapter).restore();
            if(outcome!=RestoreProtocol.Outcome.NEW_GENERATION||adapter.readPhase()!=RestoreProtocol.Phase.NONE)
                throw new IOException("Unverified restore result");
            // All handles closed, journal absent. Validate actual schemas and
            // canonical settings, then publish generation to coordinator.
            resolved();
            if(RestoreSchemaMigration.inspect(context,inc,true)!=2||RestoreSchemaMigration.inspect(context,farm,false)!=2)
                throw new IOException("Restored schema mismatch");
            RestoreLegacyRecovery.validatePair(inc,farm);
            UUID next=settings.generation();
            if(next==null||next.equals(old)||!Arrays.equals(target,settings.read()))
                throw new IOException("Restored settings mismatch");
            lease.finishVerified(next);
            return outcome;
        }
    }
    private void prepareWorkspace()throws IOException{
        RestoreStartupGate.Inspection i=resolved();
        // An orphan live replacement temp is not overwritten automatically.
        for(Path live:new Path[]{inc,farm})
            if(exists(root.resolve(live.getFileName()+".r1tmp")))throw new IOException("Orphan live replacement temp");
        if(exists(work)){
            directory(work);new RestoreJournal(work).confirmAbsent();
            if(i.v2Artifacts){
                // NONE + validated live pair: retain recognized old PREPARE
                // evidence, do not delete/reuse it. Unique private archive.
                Path archive=root.resolve("restore-v2-preserved-"+UUID.randomUUID());
                if(exists(archive))throw new IOException("Archive collision");
                Files.move(work,archive,StandardCopyOption.ATOMIC_MOVE);sync(root);
            }
        }
        if(!exists(work)){Files.createDirectory(work);sync(root);}
        try(DirectoryStream<Path> entries=Files.newDirectoryStream(work)){
            if(entries.iterator().hasNext())throw new IOException("Restore work directory not empty");
        }
    }
    private void stage(Path path,JSONObject rows,boolean incubation)throws Exception{
        Files.createFile(path);sync(work);
        try(SQLiteDatabase db=SQLiteDatabase.openDatabase(path.toString(),null,
                SQLiteDatabase.OPEN_READWRITE|FLAGS,RestoreSqlitePreparation.PRESERVE_CORRUPTION)){
            if(incubation){try(Db helper=new Db(context)){helper.onCreate(db);}}
            else{try(FarmDb helper=new FarmDb(context)){helper.onCreate(db);}}
            BackupStore.populate(db,rows,incubation?BackupStore.INCUBATION:BackupStore.FARM,2);
        }
        if(RestoreSchemaMigration.inspect(context,path,incubation)!=2)throw new IOException("Staged schema mismatch");
    }
}
