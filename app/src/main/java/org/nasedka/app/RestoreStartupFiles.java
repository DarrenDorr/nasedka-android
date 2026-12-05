package org.nasedka.app;

import android.content.Context;
import android.database.sqlite.SQLiteDatabase;
import java.io.IOException;
import java.nio.file.*;
import java.util.UUID;
import static org.nasedka.app.RestoreFileStorage.*;

/**
 * Concrete isolated startup backend. Root must be the caller's existing
 * private database directory; no live helpers opened by Application yet.
 * Caller owns the exclusive coordinator for the whole gate attempt.
 * No implicit deletion of ambiguous files. Only known v1 schemas migrate.
 */
final class RestoreStartupFiles implements RestoreStartupGate.Backend {
    private static final String INC="incuba.db", FARM=FarmDb.NAME;
    private static final String MARKER=".nasedka_restore_pending";
    static final String INIT_MARKER=".nasedka_startup_init";
    private static final String INIT_TEMP=INIT_MARKER+".r1tmp";
    private static final String[] FAMILY_SUFFIXES={"","-wal","-shm","-journal",".r1tmp"};
    private final Context context;
    private final Path root,work;
    private final RestoreSettingsPort settings;

    RestoreStartupFiles(Context context,Path root,RestoreSettingsPort settings)throws IOException{
        this.context=java.util.Objects.requireNonNull(context);
        this.root=root.toAbsolutePath().normalize();directory(this.root);
        this.work=this.root.resolve(WORK);
        this.settings=java.util.Objects.requireNonNull(settings);
    }

    // No symlinks, no open of live SQLite while inspecting restore evidence.
    private boolean file(Path path)throws IOException{
        if(!exists(path))return false;
        regular(path);return true;
    }
    private boolean family(Path path)throws IOException{
        boolean present=file(path);
        for(String suffix:new String[]{"-wal","-shm","-journal",".r1tmp"})
            present=file(path.resolveSibling(path.getFileName()+suffix))||present;
        return present;
    }
    @Override public RestoreStartupGate.Inspection inspect()throws IOException{
        return inspectInternal(null,false);
    }
    // Ignore only the one positively classified initialization family while
    // recovering its durable intent. All unrelated evidence still blocks.
    private RestoreStartupGate.Inspection inspectInternal(String owned,boolean initializing)throws IOException{
        directory(root);
        boolean marker=file(root.resolve(MARKER)), remnants=false;
        boolean classified=RestoreLegacyReceipt.classified(root,marker);
        for(String name:RestoreLegacyReceipt.NAMES){
            boolean present=family(root.resolve(name));
            if(present&&!classified)remnants=true;
        }
        // If initialization was interrupted, preserve its private staging file.
        // Do not guess that the surviving database is a fresh empty DB.
        for(String name:new String[]{INC,FARM})
            if(!name.equals(owned))remnants=family(root.resolve(name+".startup-init"))||remnants;
        if(!initializing&&(file(root.resolve(INIT_MARKER))|file(root.resolve(INIT_TEMP))))remnants=true;
        boolean inc=file(root.resolve(INC)),farm=file(root.resolve(FARM));
        // A receipt proves prior database existence, never a fresh install.
        if(classified&&(!inc||!farm)&&!marker)remnants=true;
        // Missing live base with any sidecar is not a normal fresh install.
        if(!inc && family(root.resolve(INC)))remnants=true;
        if(!farm && family(root.resolve(FARM)))remnants=true;
        boolean artifacts=file(root.resolve(INC+".r1tmp"))|file(root.resolve(FARM+".r1tmp"));
        RestoreProtocol.Phase phase=RestoreProtocol.Phase.NONE;
        if(exists(work)){
            directory(work);
            RestoreJournal journal=new RestoreJournal(work);
            RestoreJournal.Entry entry=journal.read();
            if(entry==null)journal.confirmAbsent();
            else phase=entry.phase;
            // Work is reserved for this adapter. Unknown files are evidence,
            // never treated as permission to create/overwrite a live database.
            try(java.nio.file.DirectoryStream<Path> children=Files.newDirectoryStream(work)){
                for(Path child:children){
                    regular(child);artifacts=true;
                    String name=child.getFileName().toString();
                    if(!name.matches("(restore-v2\\.journal(\\.tmp)?|((old|new)-(inc|farm)\\.db|(old|new)-prefs\\.bin|incoming-(inc|farm)\\.db)(\\.r1tmp)?)"))
                        throw new IOException("Unrecognized restore work file");
                }
            }
        }
        sync(root);
        return new RestoreStartupGate.Inspection(phase,marker,remnants,artifacts,inc,farm);
    }

    // Intent publication precedes any creation of the stage. No provenance
    // inferred from a staging filename alone. Archive, never discard, data.
    static byte[] initRecord(String name,UUID id)throws IOException{
        if((!INC.equals(name)&&!FARM.equals(name))||id==null)throw new IOException("Invalid initialization intent");
        return ("NASEDKA_INIT_1\n"+name+"\n"+id+"\n").getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    }
    private void forceRegular(Path p)throws IOException{
        regular(p);
        try(java.nio.channels.FileChannel c=java.nio.channels.FileChannel.open(
                p,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS)){c.force(true);}
    }
    private void noOtherEvidence(String owned)throws IOException{
        RestoreStartupGate.Inspection i=inspectInternal(owned,true);
        if(i.phase!=RestoreProtocol.Phase.NONE||i.legacyMarker||i.unclassifiedLegacyRemnants||
                i.v2Artifacts||readGeneration()!=null)
            throw new IOException("Initialization conflicts with existing evidence");
        // Validate the previously present partner before archiving or restarting.
        if(i.incubation&&!INC.equals(owned))RestoreSchemaMigration.inspect(context,root.resolve(INC),true);
        if(i.farm&&!FARM.equals(owned))RestoreSchemaMigration.inspect(context,root.resolve(FARM),false);
    }
    @Override public void recoverInitialization()throws IOException{
        Path marker=root.resolve(INIT_MARKER),temp=root.resolve(INIT_TEMP);
        boolean published=file(marker),unpublished=file(temp);
        if(!published&&!unpublished)return;
        if(published&&unpublished)throw new IOException("Conflicting initialization intent files");
        if(unpublished){
            // A temporary intent never authorized stage creation. Preserve it
            // only if there is no other evidence or established generation.
            noOtherEvidence(null);
            Path archive=root.resolve("startup-intent-unpublished-"+UUID.randomUUID());
            if(exists(archive))throw new IOException("Initialization archive collision");
            forceRegular(temp);
            Files.move(temp,archive,StandardCopyOption.ATOMIC_MOVE);sync(root);
            return;
        }
        if(Files.size(marker)>128)throw new IOException("Oversized initialization intent");
        byte[] bytes=Files.readAllBytes(marker);
        String[] lines=new String(bytes,java.nio.charset.StandardCharsets.US_ASCII).split("\n",-1);
        UUID id;String name;
        try{
            if(lines.length!=4)throw new IllegalArgumentException("Invalid intent");
            name=lines[1];id=UUID.fromString(lines[2]);
            if(!java.util.Arrays.equals(bytes,initRecord(name,id)))throw new IllegalArgumentException("Noncanonical intent");
        }catch(IllegalArgumentException bad){throw new IOException("Invalid initialization intent",bad);}
        forceRegular(marker);sync(root);
        noOtherEvidence(name);
        Path live=root.resolve(name),stage=root.resolve(name+".startup-init");
        Path archive=root.resolve("startup-preserved-"+id);
        boolean hasArchive=exists(archive);
        if(file(live)){
            // Rename was completed. Never replace a published database.
            if(family(stage)||hasArchive)throw new IOException("Ambiguous initialized database");
            if(RestoreSchemaMigration.inspect(context,live,INC.equals(name))!=2)
                throw new IOException("Published initialization is not v2");
            forceRegular(live);sync(root);
        }else{
            // Partially created stage (including sidecars) is evidence only.
            // A stable UUID archive makes interruption during each move retryable.
            if(family(live))throw new IOException("Unexpected missing-live sidecar");
            if(family(stage)||hasArchive){
                if(!hasArchive){Files.createDirectory(archive);sync(root);}
                directory(archive);
                try(DirectoryStream<Path> children=Files.newDirectoryStream(archive)){
                    for(Path child:children){
                        boolean known=false;
                        for(String suffix:FAMILY_SUFFIXES)
                            if(child.getFileName().toString().equals(stage.getFileName()+suffix))known=true;
                        if(!known)throw new IOException("Unknown initialization archive file");
                        regular(child);
                    }
                }
                for(String suffix:FAMILY_SUFFIXES){
                    Path source=root.resolve(stage.getFileName()+suffix),target=archive.resolve(stage.getFileName()+suffix);
                    if(file(source)){
                        if(exists(target))throw new IOException("Duplicate initialization archive member");
                        forceRegular(source);
                        Files.move(source,target,StandardCopyOption.ATOMIC_MOVE);
                        sync(archive);sync(root);
                    }
                }
                sync(archive);sync(root);
            }
        }
        Files.delete(marker);sync(root);
    }

    @Override public void recoverLegacy()throws IOException{
        if(!RestoreLegacyRecovery.recoverWithReceipt(root))throw new IOException("Legacy marker disappeared");
    }
    @Override public void recoverV2()throws IOException{
        new RestoreProtocol(new RestoreFileStorage(root,settings,null)).recover();
        if(new RestoreFileStorage(root,settings,null).readPhase()!=RestoreProtocol.Phase.NONE)
            throw new IOException("Unresolved v2 journal");
    }
    @Override public UUID readGeneration()throws IOException{
        settings.read(); // strict validation of all managed settings
        return settings.generation();
    }
    @Override public UUID initializeGeneration()throws IOException{return settings.initializeGeneration();}

    @Override public void initializeMissing(RestoreStartupGate.Inspection before)throws IOException{
        RestoreStartupGate.Inspection now=inspect();
        if(now.phase!=RestoreProtocol.Phase.NONE||now.legacyMarker||now.unclassifiedLegacyRemnants||
                now.v2Artifacts||now.incubation!=before.incubation||now.farm!=before.farm||readGeneration()!=null)
            throw new IOException("Initialization evidence changed");
        // Inspect the existing v1/v2 partner before creating the absent one;
        // migration waits until both schemas can be preflighted together.
        if(now.incubation)RestoreSchemaMigration.inspect(context,root.resolve(INC),true);
        if(now.farm)RestoreSchemaMigration.inspect(context,root.resolve(FARM),false);
        if(!now.incubation)createMissing(INC,true);
        if(!now.farm)createMissing(FARM,false);
    }
    private void createMissing(String name,boolean incubation)throws IOException{
        Path live=root.resolve(name),stage=root.resolve(name+".startup-init");
        if(family(live)||family(stage))throw new IOException("Database initialization target occupied");
        // CREATE_NEW before SQLite; no default corruption handler, no opening
        // existing live helper, no replacement of an existing file.
        Path marker=root.resolve(INIT_MARKER);
        if(exists(marker)||exists(root.resolve(INIT_TEMP)))throw new IOException("Initialization intent occupied");
        writeDurable(marker,initRecord(name,UUID.randomUUID()));
        Files.createFile(stage);sync(root);
        try(SQLiteDatabase db=SQLiteDatabase.openDatabase(stage.toString(),null,
                SQLiteDatabase.OPEN_READWRITE|SQLiteDatabase.NO_LOCALIZED_COLLATORS,
                RestoreSqlitePreparation.PRESERVE_CORRUPTION)){
            db.beginTransaction();
            try{
                if(incubation){try(Db helper=new Db(context)){helper.onCreate(db);}}
                else{try(FarmDb helper=new FarmDb(context)){helper.onCreate(db);}}
                db.setVersion(2);db.setTransactionSuccessful();
            }finally{db.endTransaction();}
        }catch(RuntimeException e){throw new IOException("Initial SQLite schema failed",e);}
        validateSingle(stage,incubation);
        if(family(live))throw new IOException("Database appeared during initialization");
        // Same private directory, exclusive access, no replacement requested.
        Files.move(stage,live,StandardCopyOption.ATOMIC_MOVE);sync(root);
        Files.delete(marker);sync(root);
    }
    private static void validateSingle(Path path,boolean incubation)throws IOException{
        RestoreSqlitePreparation.prepareClosed(path);
        try(SQLiteDatabase db=SQLiteDatabase.openDatabase(path.toString(),null,
                SQLiteDatabase.OPEN_READONLY|SQLiteDatabase.NO_LOCALIZED_COLLATORS,
                RestoreSqlitePreparation.PRESERVE_CORRUPTION)){
            RestoreLegacyRecovery.validateDatabase(db,incubation?BackupStore.INCUBATION:BackupStore.FARM);
        }catch(RuntimeException e){throw new IOException("Existing SQLite validation failed",e);}
    }
    @Override public void validatePair()throws IOException{
        RestoreStartupGate.Inspection now=inspect();
        if(!now.pair()||now.phase!=RestoreProtocol.Phase.NONE||now.legacyMarker||now.unclassifiedLegacyRemnants)
            throw new IOException("Cannot validate unresolved pair");
        Path inc=root.resolve(INC),farm=root.resolve(FARM);
        int incVersion=RestoreSchemaMigration.inspect(context,inc,true);
        int farmVersion=RestoreSchemaMigration.inspect(context,farm,false);
        // No schema change until both inputs passed preflight. If killed between
        // the two transactions, next startup accepts the known mixed versions.
        RestoreSchemaMigration.migrate(context,inc,true,incVersion);
        RestoreSchemaMigration.migrate(context,farm,false,farmVersion);
        RestoreLegacyRecovery.validatePair(inc,farm);
    }
}
