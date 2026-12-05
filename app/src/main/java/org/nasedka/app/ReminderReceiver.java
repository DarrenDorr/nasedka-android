package org.nasedka.app;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

public final class ReminderReceiver extends BroadcastReceiver {
    public static final String ACTION_FIRE="org.nasedka.app.FIRE",ACTION_DONE="org.nasedka.app.DONE",
            ACTION_SNOOZE="org.nasedka.app.SNOOZE",ACTION_TICK="org.nasedka.app.TICK",ACTION_TEST="org.nasedka.app.TEST";
    @Override public void onReceive(Context context,Intent intent){
        if(intent==null)return;
        String action=intent.getAction();
        if(ACTION_TEST.equals(action)){
            long at=intent.getLongExtra("scheduled_at",0);
            DataAccessCoordinator.Admission a=RestoreGenerationIntent.admit(NasedkaRuntime.ACCESS,intent,
                    RestoreGenerationIntent.Kind.DIAGNOSTIC,Long.toString(at));
            if(a.lease==null){
                if(a.status!=DataAccessCoordinator.AdmissionStatus.STALE&&at>0&&at<=System.currentTimeMillis())
                    AlarmScheduler.retryDelayed(context,intent,at+2L*60L*60L*1000L);
                return;
            }
            try(DataAccessCoordinator.Lease l=a.lease){AlarmScheduler.testReceived(context,at);}
            return;
        }
        if(ACTION_TICK.equals(action)){
            DataAccessCoordinator.Admission a=RestoreGenerationIntent.admit(NasedkaRuntime.ACCESS,intent,
                    RestoreGenerationIntent.Kind.INC_TICK,"rolling");
            if(a.lease==null){NasedkaRuntime.requestReplan();return;}
            try(DataAccessCoordinator.Lease l=a.lease){
                long at=intent.getLongExtra("scheduled_at",0);
                if(at==Prefs.get(context).getLong("next_alarm_at",0))AlarmScheduler.deliverTick(context,at);
                AlarmScheduler.reschedule(context);
            }
            return;
        }
        RestoreGenerationIntent.Kind kind;
        if(ACTION_DONE.equals(action))kind=RestoreGenerationIntent.Kind.DONE;
        else if(ACTION_SNOOZE.equals(action))kind=RestoreGenerationIntent.Kind.SNOOZE;
        else if(ACTION_FIRE.equals(action))kind=RestoreGenerationIntent.Kind.FIRE;
        else return;
        String key=intent.getStringExtra("key");long batch=intent.getLongExtra("batch",-1);
        if(key==null||batch<1)return;
        DataAccessCoordinator.Admission a=RestoreGenerationIntent.admit(NasedkaRuntime.ACCESS,intent,kind,batch+":"+key);
        if(a.lease==null){
            if(a.status!=DataAccessCoordinator.AdmissionStatus.STALE)NasedkaRuntime.tell(context);
            if(kind==RestoreGenerationIntent.Kind.FIRE){
                if(a.status!=DataAccessCoordinator.AdmissionStatus.STALE)
                    AlarmScheduler.retryDelayed(context,intent,intent.getLongExtra("retry_until",0));
                NasedkaRuntime.requestReplan();
            }
            return;
        }
        try(DataAccessCoordinator.Lease l=a.lease){
            Reminder reminder=null;
            try(Db db=new Db(context)){
                Batch b=db.batch(batch);
                if(b==null||!b.active||db.doneKeys(batch).contains(key))return;
                for(Reminder item:AlarmScheduler.plan(context,b))if(item.key.equals(key)){reminder=item;break;}
                if(reminder==null||reminder.at>System.currentTimeMillis())return;
                if(kind==RestoreGenerationIntent.Kind.DONE)db.complete(reminder);
            }
            if(kind==RestoreGenerationIntent.Kind.FIRE){
                if(Prefs.notifications(context))Notifications.show(context,reminder);
            }else if(kind==RestoreGenerationIntent.Kind.DONE)Notifications.dismiss(context,key);
            else{
                AlarmScheduler.snooze(context,key,batch,reminder.type,reminder.title,reminder.message);
                Notifications.dismiss(context,key);
            }
            AlarmScheduler.reschedule(context);
        }
    }
}
