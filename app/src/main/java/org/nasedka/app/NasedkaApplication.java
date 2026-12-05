package org.nasedka.app;
import android.app.Application;
public final class NasedkaApplication extends Application {
    @Override public void onCreate(){
        super.onCreate();NasedkaRuntime.start(this);
    }
}
