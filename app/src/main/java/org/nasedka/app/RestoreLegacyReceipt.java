package org.nasedka.app;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.Arrays;
import static org.nasedka.app.RestoreFileStorage.*;

/**
 * Classifies only fixed legacy remnants after proven marker-based rollback.
 * This is an integrity receipt in a private directory, not an authentication
 * signature. Keep remnants in place. Never infer provenance from hashes alone.
 * Caller owns exclusive recovery, and must not run legacy writer afterwards.
 */
final class RestoreLegacyReceipt {
    static final String NAME=".nasedka_legacy_resolved";
    static final String TEMP=NAME+".tmp";
    static final String[] NAMES={"incuba.db.pre_restore.bak","nasedka_farm.db.pre_restore.bak",
            "incuba_restore_stage.db","farm_restore_stage.db"};
    private RestoreLegacyReceipt(){}

    private static byte[] expected(Path root)throws IOException{
        StringBuilder body=new StringBuilder("NASEDKA_LEGACY_RESOLVED_1\n");
        for(String name:NAMES){
            Path p=root.resolve(name);
            noSidecars(p);
            if(exists(root.resolve(name+".r1tmp")))throw new IOException("Unclassified legacy temp");
            body.append(name).append(' ').append(exists(p)?hash(p):"ABSENT").append('\n');
        }
        return body.toString().getBytes(StandardCharsets.US_ASCII);
    }
    private static void verify(Path root,byte[] wanted)throws IOException{
        Path path=root.resolve(NAME);regular(path);
        if(Files.size(path)!=wanted.length||!Arrays.equals(Files.readAllBytes(path),wanted))
            throw new IOException("Legacy receipt mismatch; preserve evidence");
    }
    private static void force(Path path)throws IOException{
        regular(path);
        try(FileChannel channel=FileChannel.open(path,StandardOpenOption.WRITE,LinkOption.NOFOLLOW_LINKS)){
            channel.force(true);
        }
    }
    /** A missing receipt is not proof. No side effects beyond re-forcing it. */
    static boolean classified(Path root,boolean marker)throws IOException{
        Path path=root.resolve(NAME),temp=root.resolve(TEMP);
        if(exists(temp)){
            regular(temp);
            if(!marker||exists(path))throw new IOException("Ambiguous legacy receipt temp");
        }
        if(!exists(path))return false;
        byte[] wanted=expected(root);
        verify(root,wanted);force(path);sync(root);verify(root,wanted);
        return true;
    }

    /** Invoked only inside successful rollback while the historical marker remains. */
    static void record(Path root)throws IOException{
        if(!exists(root.resolve(".nasedka_restore_pending")))
            throw new IOException("Legacy receipt requires active marker");
        byte[] wanted=expected(root);
        Path path=root.resolve(NAME),temp=root.resolve(TEMP);
        if(exists(path)){
            if(exists(temp))throw new IOException("Ambiguous legacy receipt temp");
            verify(root,wanted);force(path);sync(root);verify(root,wanted);return;
        }
        // Only our fixed, unpublished temp can be discarded; original
        // marker and all old/staged databases remain available to retry.
        if(exists(temp)){regular(temp);Files.delete(temp);sync(root);}
        try(FileChannel out=FileChannel.open(temp,StandardOpenOption.CREATE_NEW,StandardOpenOption.WRITE)){
            ByteBuffer buffer=ByteBuffer.wrap(wanted);
            while(buffer.hasRemaining())out.write(buffer);
            out.force(true);
        }
        Files.move(temp,path,StandardCopyOption.ATOMIC_MOVE);
        sync(root);verify(root,wanted);
    }
}
