package fr.ambilight.eurodomest;
import android.content.*;
/** Only connected-device monitoring is launched at boot, never MediaProjection. */
public final class BootReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context c,Intent i){
        if(i==null||!Intent.ACTION_BOOT_COMPLETED.equals(i.getAction()))return;
        Settings s=new Settings(c);
        if(s.autoWake()&&s.approved()&&s.rgbic()&&s.hasSecret()){
            try{CaptureService.monitor(c);}catch(RuntimeException e){
                s.setLastStandbyStatus("Démarrage automatique refusé par Android : ouvrir Ambilight");
            }
        }
    }
}
