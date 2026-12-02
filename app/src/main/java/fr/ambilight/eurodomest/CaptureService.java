package fr.ambilight.eurodomest;

import android.app.*;
import android.content.*;
import android.content.pm.ServiceInfo;
import android.graphics.PixelFormat;
import android.hardware.display.*;
import android.media.*;
import android.media.projection.*;
import android.os.*;
import java.nio.ByteBuffer;

/** A single Tuya writer serves both screen-power monitoring and optional MediaProjection.
 * The monitor never requires a capture token; only a user-authorized START creates a display.
 */
public final class CaptureService extends Service {
    public static final String START="fr.ambilight.eurodomest.autonome.START";
    public static final String MONITOR="fr.ambilight.eurodomest.autonome.MONITOR";
    public static final String EXTRA_RESULT="permission_result",EXTRA_DATA="permission_data";
    private static final String STORE="ambilight_v07_media_runtime";
    private static final int WIDTH=160,HEIGHT=90,ID=49041;
    private static final long SEND_MS=200,STALE_MS=2400;
    private final Handler main=new Handler(Looper.getMainLooper());
    private Settings cfg;
    private PowerManager power;
    private PowerManager.WakeLock transitionLock;
    private volatile boolean running,interactive,shutdown,projectionActive;
    private volatile long powerEpoch,awakeAt,latestAt,received,sampled,sent,failures,ackMs,responseMax,fps;
    private volatile FrameAnalyzer.Colors latest;
    private volatile String state="Arrêté",rawSwatches="",outSwatches="";
    private volatile int zones=4;
    private volatile int[] mapping;
    private volatile ColorEngine.Config colorConfig;
    private FrameAnalyzer analyzer;
    private HandlerThread captureThread;
    private Handler captureHandler;
    private MediaProjection projection;
    private VirtualDisplay display;
    private volatile ImageReader reader;
    private Thread writer;
    private long lastRead,windowStart,windowReads;
    private boolean registered;
    private final BroadcastReceiver receiver=new BroadcastReceiver(){
        @Override public void onReceive(Context ctx,Intent i){
            String a=i.getAction();
            if(Intent.ACTION_SHUTDOWN.equals(a)){shutdown=true;updatePower(false,"Arrêt Android");}
            else if(Intent.ACTION_SCREEN_OFF.equals(a))updatePower(false,"Veille Android");
            else if(Intent.ACTION_SCREEN_ON.equals(a)&&!shutdown)updatePower(true,"Réveil Android");
        }
    };
    public static void start(Context context,int code,Intent result){
        context.startForegroundService(new Intent(context,CaptureService.class).setAction(START)
            .putExtra(EXTRA_RESULT,code).putExtra(EXTRA_DATA,result));
    }
    public static void monitor(Context context){
        context.startForegroundService(new Intent(context,CaptureService.class).setAction(MONITOR));
    }
    public static void stop(Context context){
        context.stopService(new Intent(context,CaptureService.class));
    }
    @Override public void onCreate(){
        super.onCreate();cfg=new Settings(this);power=(PowerManager)getSystemService(POWER_SERVICE);
        interactive=power==null||power.isInteractive();
        awakeAt=SystemClock.elapsedRealtime();
        IntentFilter filter=new IntentFilter();
        filter.addAction(Intent.ACTION_SCREEN_ON);filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_SHUTDOWN);
        registerReceiver(receiver,filter);registered=true;
    }
    private void foreground(boolean capture){
        NotificationManager nm=(NotificationManager)getSystemService(NOTIFICATION_SERVICE);
        nm.createNotificationChannel(new NotificationChannel("ambilight_v13","Ambilight TCL",NotificationManager.IMPORTANCE_LOW));
        PendingIntent pi=PendingIntent.getActivity(this,0,new Intent(this,MainActivity.class),
            PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT);
        Notification n=new Notification.Builder(this,"ambilight_v13")
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle(capture?"Ambilight TCL · synchronisation":"Ambilight TCL · surveillance TV")
            .setContentText(capture?"Capture autorisée · contrôle local":"Allumage / extinction automatique · ouvrir pour synchroniser")
            .setContentIntent(pi).setOngoing(true).build();
        if(Build.VERSION.SDK_INT>=29){
            int type=ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE;
            if(capture)type|=ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION;
            startForeground(ID,n,type);
        }else startForeground(ID,n);
    }
    @Override public int onStartCommand(Intent intent,int flags,int startId){
        boolean capture=intent!=null&&START.equals(intent.getAction());
        if(!cfg.approved()||!cfg.rgbic()||!cfg.hasSecret()||(!capture&&!cfg.autoWake())){
            stopSelf();return START_NOT_STICKY;
        }
        if(running&&!capture)return cfg.autoWake()?START_STICKY:START_NOT_STICKY;
        try{
            if(!running)foreground(false);
            if(!running){
                zones=cfg.zones();mapping=cfg.mapping(zones);colorConfig=cfg.colorConfig();
                running=true;
                interactive=power==null||power.isInteractive();
                awakeAt=SystemClock.elapsedRealtime();powerEpoch++;
                state="Surveillance active · attente de capture";
                writer=new Thread(this::writeLoop,"Ambilight-Tuya");
                writer.start();
            }
            if(capture){
                releaseProjection(true);
                zones=cfg.zones();mapping=cfg.mapping(zones);colorConfig=cfg.colorConfig();
                int result=intent.getIntExtra(EXTRA_RESULT,Activity.RESULT_CANCELED);
                Intent token=intent.getParcelableExtra(EXTRA_DATA);
                if(result!=Activity.RESULT_OK||token==null)throw new IllegalStateException("Consentement absent");
                foreground(true);
                MediaProjectionManager mgr=(MediaProjectionManager)getSystemService(MEDIA_PROJECTION_SERVICE);
                MediaProjection p=mgr.getMediaProjection(result,token);
                if(p==null)throw new IllegalStateException("Projection absente");
                projection=p;
                p.registerCallback(new MediaProjection.Callback(){
                    @Override public void onStop(){
                        if(projection!=p)return;
                        releaseProjection(false);
                        state="Capture révoquée par Android · nouvel accord nécessaire";
                        cfg.setLastStandbyStatus(state);save();
                        if(!cfg.autoWake())stopSelf();else try{foreground(false);}catch(RuntimeException e){stopSelf();}
                    }
                },main);
                analyzer=new FrameAnalyzer();lastRead=0;windowStart=0;windowReads=0;fps=0;
                captureThread=new HandlerThread("Ambilight-Image");captureThread.start();
                captureHandler=new Handler(captureThread.getLooper());
                reader=ImageReader.newInstance(WIDTH,HEIGHT,PixelFormat.RGBA_8888,3);
                reader.setOnImageAvailableListener(this::onImage,captureHandler);
                display=p.createVirtualDisplay("Ambilight-TCL",WIDTH,HEIGHT,
                    getResources().getConfiguration().densityDpi,DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    reader.getSurface(),null,captureHandler);
                projectionActive=true;latest=null;latestAt=0;powerEpoch++;
                if(!interactive)display.setSurface(null);
                state="Capture autorisée · attente image fraîche";
            }
            save();
        }catch(Exception e){
            releaseProjection(true);
            state="Capture impossible : "+e.getClass().getSimpleName();
            save();
            if(cfg.autoWake()&&running){try{foreground(false);}catch(Exception ex){stopSelf();}}
            else stopSelf();
        }
        return cfg.autoWake()?START_STICKY:START_NOT_STICKY;
    }
    /** All projection lifecycle and screen transitions are on main. */
    private void updatePower(boolean on,String reason){
        if(!running)return;
        if(interactive==on&&!shutdown)return;
        interactive=on;latest=null;latestAt=0;powerEpoch++;
        if(on){awakeAt=SystemClock.elapsedRealtime();state=reason+" · attente de réseau/image";}
        else{
            state=reason+" · extinction DP20 demandée";
            if(cfg.offOnTvStandby())holdTransitionLock();
        }
        if(display!=null){
            try{display.setSurface(on&&reader!=null?reader.getSurface():null);}
            catch(RuntimeException e){releaseProjection(true);if(cfg.autoWake())foreground(false);}
        }
        cfg.setLastStandbyStatus(state);save();
    }
    private synchronized void holdTransitionLock(){
        if(power==null)return;
        try{
            if(transitionLock==null){
                transitionLock=power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,"AmbilightTCL:powerTransition");
                transitionLock.setReferenceCounted(false);
            }
            transitionLock.acquire(12000);
        }catch(RuntimeException ignored){}
    }
    private synchronized void releaseTransitionLock(){
        if(transitionLock!=null&&transitionLock.isHeld())try{transitionLock.release();}catch(RuntimeException ignored){}
    }
    private void releaseProjection(boolean stop){
        projectionActive=false;latest=null;latestAt=0;powerEpoch++;
        if(display!=null){display.release();display=null;}
        if(reader!=null){reader.setOnImageAvailableListener(null,null);reader.close();reader=null;}
        MediaProjection p=projection;projection=null;
        if(stop&&p!=null)try{p.stop();}catch(RuntimeException ignored){}
        if(captureThread!=null){captureThread.quitSafely();captureThread=null;}
    }
    private void onImage(ImageReader from){
        Image im=null;
        long epoch=powerEpoch;
        try{
            im=from.acquireLatestImage();
            if(im==null||from!=reader||!running||!interactive||!projectionActive)return;
            received++;long now=SystemClock.elapsedRealtime();
            if(now-lastRead<80)return;lastRead=now;
            Image.Plane plane=im.getPlanes()[0];
            FrameAnalyzer.Colors result=analyzer.analyzeZones(plane.getBuffer(),im.getWidth(),im.getHeight(),
                plane.getRowStride(),plane.getPixelStride(),zones);
            if(epoch!=powerEpoch||from!=reader||!interactive||!projectionActive)return;
            latest=result;latestAt=now;sampled++;windowReads++;
            if(windowStart==0)windowStart=now;
            if(now-windowStart>=4000){fps=windowReads*1000/(now-windowStart);windowStart=now;windowReads=0;}
        }catch(RuntimeException e){if(running&&projectionActive)failures++;}
        finally{if(im!=null)im.close();}
    }
    private TuyaClient connect() throws Exception{
        return new TuyaClient(cfg.id(),cfg.ip(),cfg.secret(),cfg.version());
    }
    private static String palette(int[][] rgb){
        if(rgb==null)return "";
        StringBuilder b=new StringBuilder();
        final char[] digits="0123456789ABCDEF".toCharArray();
        for(int[] row:rgb){if(b.length()>0)b.append(',');
            for(int v:row){v=Math.max(0,Math.min(255,v));b.append(digits[v>>4]).append(digits[v&15]);}}
        return b.toString();
    }
    private void writeLoop(){
        TuyaClient client=null;
        int[][] previous=null;
        long epoch=-1,retry=0,lastSend=0,lastReport=0,lastPoll=0;
        Boolean powered=null;
        boolean fallbackSent=false,staleBlack=false,everSynced=false;
        int attempts=0;
        try{
            while(running){
                try{Thread.sleep(interactive?25:250);}catch(InterruptedException e){break;}
                long now=SystemClock.elapsedRealtime();
                if(now-lastPoll>=1000&&!shutdown){
                    lastPoll=now;boolean actual=power==null||power.isInteractive();
                    if(actual!=interactive)main.post(()->{if(!shutdown&&running)updatePower(power==null||power.isInteractive(),"État Android");});
                }
                if(now-lastReport>=1500&&interactive){save();lastReport=now;}
                long current=powerEpoch;
                if(current!=epoch){epoch=current;powered=null;previous=null;fallbackSent=false;staleBlack=false;everSynced=false;retry=0;attempts=0;}
                if(now<retry)continue;
                if(!interactive||shutdown){
                    if(!cfg.offOnTvStandby()||Boolean.FALSE.equals(powered)||attempts>=3){
                        releaseTransitionLock();continue;
                    }
                    try{
                        if(client==null)client=connect();
                        client.setPower(false);powered=false;
                        client.close();client=null;outSwatches="";
                        state="Veille : DP20=false acquitté";
                        cfg.setLastStandbyStatus(state);save();releaseTransitionLock();
                    }catch(Exception ex){
                        failures++;attempts++;if(client!=null){client.close();client=null;}
                        retry=now+1000L*attempts;
                        state="Veille : extinction non confirmée (essai "+attempts+"/3)";
                        cfg.setLastStandbyStatus(state);save();
                        if(attempts>=3)releaseTransitionLock();
                    }
                    continue;
                }
                FrameAnalyzer.Colors f=latest;
                boolean fresh=projectionActive&&f!=null&&now-latestAt<STALE_MS;
                if(!fresh&&!everSynced&&now-awakeAt<1800)continue;
                if(!fresh&&!everSynced&&!cfg.autoWake())continue;
                if(!fresh&&everSynced){
                    if(!cfg.blackVerified()||staleBlack)continue;
                    try{
                        if(client==null)client=connect();
                        client.setFourColors(ColorEngine.black(zones),cfg.uiSegments());
                        previous=ColorEngine.black(zones);outSwatches=palette(previous);staleBlack=true;
                        state="Capture sans image · noir RGBIC envoyé";save();
                    }catch(Exception ex){failures++;if(client!=null){client.close();client=null;}retry=now+2000;}
                    continue;
                }
                if(!fresh&&fallbackSent)continue;
                if(now-lastSend<SEND_MS)continue;
                try{
                    int[][] output;
                    if(fresh){
                        output=ColorEngine.temporal(previous,SegmentMapping.apply(
                            ColorEngine.correct(f.rgb,colorConfig),mapping),colorConfig.smooth);
                        if(Boolean.TRUE.equals(powered)&&!ColorEngine.sendNeeded(previous,output)&&!fallbackSent)continue;
                    }else{
                        output=new int[zones][3];for(int i=0;i<zones;i++)output[i]=new int[]{38,28,18};
                    }
                    if(epoch!=powerEpoch||!interactive||!running)continue;
                    if(client==null)client=connect();
                    if(!Boolean.TRUE.equals(powered)){
                        client.setPower(true);powered=true;
                        cfg.setLastStandbyStatus("TV active : DP20=true acquitté");
                    }
                    if(epoch!=powerEpoch||!interactive||!running)continue;
                    lastSend=SystemClock.elapsedRealtime();
                    client.setFourColors(output,cfg.uiSegments());
                    ackMs=SystemClock.elapsedRealtime()-lastSend;responseMax=Math.max(responseMax,ackMs);
                    previous=output;sent++;attempts=0;outSwatches=palette(output);
                    if(fresh){
                        rawSwatches=palette(f.rgb);everSynced=true;fallbackSent=false;staleBlack=false;
                        state="Synchronisation active · "+zones+" zones · reprise automatique";
                    }else{
                        fallbackSent=true;
                        state="LED allumées · ambiance de secours · autoriser la capture si nécessaire";
                        // Free the socket while only monitoring; next wake/capture reconnects.
                        client.close();client=null;
                    }
                    save();
                }catch(Exception ex){
                    failures++;attempts++;if(client!=null){client.close();client=null;}
                    powered=null;previous=null;retry=now+Math.min(8000,1000L*attempts);
                    state="Tuya indisponible · reconnexion automatique ("+ex.getClass().getSimpleName()+")";save();
                }
            }
        }finally{
            if(client!=null){
                if(!interactive&&cfg.offOnTvStandby()&&!Boolean.FALSE.equals(powered)){
                    try{client.setPower(false);}catch(Exception ignored){}
                }else if(interactive&&cfg.blackOnStop()&&everSynced){
                    try{client.setFourColors(ColorEngine.black(zones),cfg.uiSegments());}catch(Exception ignored){}
                }
                client.close();
            }
            releaseTransitionLock();
        }
    }
    private void save(){
        FrameAnalyzer.Colors f=latest;
        String status=state+"\nTV interactive : "+interactive+" | session capture : "+projectionActive+
            " | réveil automatique : "+cfg.autoWake()+
            "\nImages reçues : "+received+" | analysées : "+sampled+" | FPS : "+fps+
            " | âge : "+(f==null?-1:SystemClock.elapsedRealtime()-latestAt)+" ms"+
            "\nCommandes RGBIC : "+sent+" | réponse "+ackMs+" ms (max "+responseMax+") | erreurs "+failures+
            "\nBandes : haut "+(f==null?0:f.upper)+" / bas "+(f==null?0:f.lower)+
            " / gauche "+(f==null?0:f.left)+" / droite "+(f==null?0:f.right)+" px"+
            "\nDernier événement : "+cfg.lastStandbyStatus();
        getSharedPreferences(STORE,MODE_PRIVATE).edit().putString("status",status)
            .putString("preview_source",rawSwatches).putString("preview_output",outSwatches).apply();
    }
    @Override public void onDestroy(){
        running=false;
        if(registered){try{unregisterReceiver(receiver);}catch(RuntimeException ignored){}registered=false;}
        releaseProjection(true);
        if(writer!=null)writer.interrupt();
        releaseTransitionLock();state="Surveillance et capture arrêtées";save();super.onDestroy();
    }
    @Override public IBinder onBind(Intent i){return null;}
}
