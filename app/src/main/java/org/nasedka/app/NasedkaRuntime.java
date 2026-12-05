package org.nasedka.app;

import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.CompoundButton;
import android.widget.Toast;
import java.io.IOException;
import java.nio.file.*;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Joint runtime candidate: one application-scoped admission controller. */
final class NasedkaRuntime {
    static final DataAccessCoordinator ACCESS=new DataAccessCoordinator();
    private static final Handler MAIN=new Handler(Looper.getMainLooper());
    private static final ExecutorService WORKER=Executors.newSingleThreadExecutor();
    private static Context app;
    private static boolean starting,replanQueued;
    private static volatile RestoreBackupService service;
    private NasedkaRuntime(){}
    static void start(Context context){app=context.getApplicationContext();retryStartup();}
    static void retryStartup(){
        if(starting||!(ACCESS.state()==DataAccessCoordinator.State.STARTING||
                ACCESS.state()==DataAccessCoordinator.State.RECOVERY_REQUIRED))return;
        starting=true;
        WORKER.execute(()->{
            try{
                Path root=app.getDatabasePath("incuba.db").getParentFile().toPath();
                if(!Files.exists(root,LinkOption.NOFOLLOW_LINKS)){
                    Files.createDirectory(root);RestoreFileStorage.sync(root.getParent());
                }
                RestoreSettingsPort settings=new RestoreSettingsPort(app.getSharedPreferences("incuba_settings",Context.MODE_PRIVATE));
                service=new RestoreBackupService(app,root,app.getFilesDir().toPath()
                        .resolve("nasedka_before_last_restore.json"),settings,ACCESS);
                RestoreStartupGate.attempt(ACCESS,new RestoreStartupFiles(app,root,settings));
            }catch(Exception failure){
                // Fail closed even if provisioning failed before the gate acquired its ticket.
                try(DataAccessCoordinator.Lease ignored=ACCESS.claim(ACCESS.tryReserve(DataAccessCoordinator.Work.RECOVERY))){}
                android.util.Log.e("Nasedka","Startup verification failed",failure);
            }finally{MAIN.post(()->{starting=false;requestReplan();});}
        });
    }
    static RestoreBackupService backup()throws IOException{
        RestoreBackupService s=service;if(s==null)throw new IOException("Данные ещё не готовы.");return s;
    }
    static void require(){ACCESS.requireShortOwner();}
    static DataAccessCoordinator.Token token(){return ACCESS.currentToken();}
    static void stamp(Intent i,RestoreGenerationIntent.Kind kind,String subject){
        i.setData(RestoreGenerationIntent.identity(token().generation(),kind,subject));
    }
    static void tell(Context c){Toast.makeText(c,"Данные заняты или экран устарел. Повторите действие после проверки.",Toast.LENGTH_LONG).show();}
    static boolean run(Context c,DataAccessCoordinator.Token t,Runnable task){
        try(DataAccessCoordinator.Lease lease=t==null?null:ACCESS.tryShort(t)){
            if(lease==null){tell(c);return false;}task.run();return true;
        }
    }
    static boolean shortOperation(Runnable task){
        try(DataAccessCoordinator.Lease lease=ACCESS.tryShort()){
            if(lease==null)return false;task.run();return true;
        }
    }
    static View.OnClickListener click(Context c,View.OnClickListener action){
        DataAccessCoordinator.Token t=token();return v->run(c,t,()->action.onClick(v));
    }
    static DialogInterface.OnClickListener dialog(Context c,DialogInterface.OnClickListener action){
        DataAccessCoordinator.Token t=token();return (d,w)->run(c,t,()->action.onClick(d,w));
    }
    static DialogInterface.OnShowListener shown(Context c,DialogInterface.OnShowListener action){
        DataAccessCoordinator.Token t=token();return d->run(c,t,()->action.onShow(d));
    }
    static CompoundButton.OnCheckedChangeListener checked(Context c,CompoundButton.OnCheckedChangeListener action){
        DataAccessCoordinator.Token t=token();return (v,value)->run(c,t,()->action.onCheckedChanged(v,value));
    }
    static void requestReplan(){
        MAIN.post(()->{if(replanQueued)return;replanQueued=true;MAIN.post(NasedkaRuntime::replan);});
    }
    private static void replan(){
        replanQueued=false;
        if(app==null)return;
        DataAccessCoordinator.State state=ACCESS.state();
        if(state==DataAccessCoordinator.State.STARTING||state==DataAccessCoordinator.State.RECOVERY_REQUIRED)return;
        try{
            if(!shortOperation(()->{AlarmScheduler.reschedule(app);FarmTaskScheduler.reschedule(app);})){
                replanQueued=true;MAIN.postDelayed(NasedkaRuntime::replan,500);
            }
        }catch(RuntimeException e){android.util.Log.e("Nasedka","Reschedule failed",e);}
    }
}
