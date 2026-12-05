package org.nasedka.app;

import android.content.Intent;
import android.net.Uri;
import java.util.List;
import java.util.UUID;

/**
 * Isolated PendingIntent identity and admission helper. Receivers must map
 * their allowlisted action/component to the expected Kind and derive the
 * subject from validated extras before calling admit. No authentication for
 * exported intents; exported navigation must never authorize mutation.
 * No production callbacks wired by this component.
 */
final class RestoreGenerationIntent {
    enum Kind { FIRE,DONE,SNOOZE,INC_TICK,FARM_TICK,BATCH_OPEN,FARM_OPEN,DIAGNOSTIC }
    private RestoreGenerationIntent(){}
    private static boolean validSubject(String subject){
        if(subject==null||subject.isEmpty()||subject.length()>512)return false;
        for(int i=0;i<subject.length();i++)if(Character.isISOControl(subject.charAt(i)))return false;
        return java.nio.charset.StandardCharsets.UTF_8.newEncoder().canEncode(subject);
    }
    static Uri identity(UUID generation,Kind kind,String subject){
        if(generation==null||kind==null||!validSubject(subject))throw new IllegalArgumentException("Invalid action identity");
        return new Uri.Builder().scheme("nasedka").authority("generation")
                .appendPath("v1").appendPath(generation.toString()).appendPath(kind.name()).appendPath(subject).build();
    }
    static void stamp(Intent intent,DataAccessCoordinator.Lease lease,Kind kind,String subject){
        if(intent==null||intent.getComponent()==null)throw new IllegalArgumentException("Explicit intent required");
        intent.setData(identity(lease.capture().generation(),kind,subject));
    }
    static UUID parse(Intent intent,Kind kind,String subject){
        if(intent==null||intent.getComponent()==null||kind==null||!validSubject(subject))return null;
        Uri data=intent.getData();if(data==null)return null;
        try{
            List<String> paths=data.getPathSegments();
            if(paths.size()!=4)return null;
            UUID generation=UUID.fromString(paths.get(1));
            // Reject noncanonical UUID/escaping, alternate scheme/host, extra
            // query/fragment, kind or subject mismatch, unversioned actions.
            return identity(generation,kind,subject).toString().equals(data.toString())?generation:null;
        }catch(IllegalArgumentException invalid){return null;}
    }
    static DataAccessCoordinator.Admission admit(DataAccessCoordinator coordinator,Intent intent,Kind expected,String subject){
        return coordinator.admitGeneration(parse(intent,expected,subject));
    }
}
