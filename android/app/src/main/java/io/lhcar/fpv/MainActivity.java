package io.lhcar.fpv;

import android.app.Activity;
import android.util.Log;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.*;
import android.net.wifi.WifiManager;
import android.os.Build;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import android.view.*;
import android.widget.*;
import java.util.concurrent.*;
import java.net.Inet4Address;
import mobile.Mobile;
import mobile.Session;

public class MainActivity extends Activity {
 private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
 private final ScheduledExecutorService videoWorker = Executors.newSingleThreadScheduledExecutor();
 private final Handler ui = new Handler(Looper.getMainLooper());
 private volatile Session session;
 // Empty means physical LHCar; otherwise explicitly selected simulator, never fallback to the car.
 private volatile String simulatorHost="";
 private boolean simulation(){return !simulatorHost.isEmpty();}
 private String targetHost(){return simulation()?simulatorHost:"192.168.18.1";}
 private String targetLabel(){return simulation()?"SIM | ":"";}
 private static int ipv4Bits(String value){
    String[] parts=value.split("\\.",-1);
    if(parts.length!=4)throw new IllegalArgumentException("IPv4");
    int ip=0;
    for(String part:parts){
        if(!part.matches("0|[1-9][0-9]{0,2}"))throw new IllegalArgumentException("IPv4");
        int n=Integer.parseInt(part);
        if(n>255)throw new IllegalArgumentException("IPv4");
        ip=(ip<<8)|n;
    }
    return ip;
 }
 private static boolean localSimulatorHost(String host){
    try{
        int ip=ipv4Bits(host);
        int a=(ip>>>24)&255,b=(ip>>>16)&255;
        return !host.equals("192.168.18.1")&&(a==10||(a==172&&b>=16&&b<=31)||(a==192&&b==168));
    }catch(IllegalArgumentException ex){return false;}
 }
 private void simulatorSettings(){
    disarm();
    EditText field=new EditText(this);
    field.setSingleLine(true);
    field.setInputType(android.text.InputType.TYPE_CLASS_TEXT|android.text.InputType.TYPE_TEXT_VARIATION_URI);
    field.setText(simulatorHost);
    field.setHint(tr("Laptop IPv4 address","IPv4 ноутбука"));
    android.app.AlertDialog dialog=new android.app.AlertDialog.Builder(this)
        .setTitle(tr("Simulator address","Адрес симулятора"))
        .setMessage(tr("Enter the laptop LAN IPv4. Leave empty for real car. Both devices must use the same local Wi-Fi.","Введите локальный IPv4 ноутбука. Пустое поле — настоящая машинка. Телефон и ноутбук должны быть в одной Wi-Fi сети."))
        .setView(field).setPositiveButton("OK",null).setNegativeButton(android.R.string.cancel,null).create();
    dialog.setOnShowListener(v->dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener(button->{
        String host=field.getText().toString().trim();
        if(!host.isEmpty()&&!localSimulatorHost(host)){field.setError(tr("Enter a private LAN IPv4 (not car IP)","Нужен локальный IPv4 (не IP машинки)"));return;}
        if(!host.equals(simulatorHost)){
            disconnect();
            simulatorHost=host;
            getPreferences(0).edit().putString("simulatorHost",host).apply();
            status.setText(targetLabel()+tr("Disconnected","Отключено"));
            overlay(targetLabel()+tr("Press Connect","Нажмите Подключить"));
        }
        dialog.dismiss();
    }));
    dialog.show();
 }
 private volatile boolean lowLatency;
 private WifiManager.WifiLock wifiLock; // worker-owned
 private final AtomicReference<Runnable> latestUi = new AtomicReference<>();
 private final AtomicBoolean uiPending = new AtomicBoolean();
 private final AtomicReference<Bitmap> pendingBitmap=new AtomicReference<>();
 private final AtomicLong presented = new AtomicLong();
 private void postLatest(Runnable update) {
    latestUi.set(update);
    if(uiPending.compareAndSet(false,true)) ui.post(this::drainLatest);
 }
 private void drainLatest() {
    try { Runnable r=latestUi.getAndSet(null); if(r!=null)r.run(); }
    finally { uiPending.set(false); if(latestUi.get()!=null && uiPending.compareAndSet(false,true))ui.post(this::drainLatest); }
 }
 private void updateWifiLock() {
    boolean wanted=lowLatency && active && session!=null;
    try {
        if(wanted && wifiLock==null) {
            WifiManager manager=(WifiManager)getApplicationContext().getSystemService(WIFI_SERVICE);
            if(manager==null)throw new IllegalStateException("WifiManager unavailable");
            WifiManager.WifiLock lock=manager.createWifiLock(Build.VERSION.SDK_INT>=29?WifiManager.WIFI_MODE_FULL_LOW_LATENCY:WifiManager.WIFI_MODE_FULL_HIGH_PERF,"LHCar:FPV");
            lock.setReferenceCounted(false); lock.acquire(); wifiLock=lock;
            Log.i("LHCar","WifiLock acquired: "+lock.isHeld());
        } else if(!wanted && wifiLock!=null) {
            if(wifiLock.isHeld())wifiLock.release(); wifiLock=null;
            Log.i("LHCar","WifiLock released");
        }
    } catch(RuntimeException e) { Log.e("LHCar","WifiLock operation failed",e); }
 }

 private volatile float steering, throttle;
 private float actualSteering, actualThrottle;
 private AxisStick steerStick, gasStick;
 private volatile int mode; // 0 touch, 1 FPV, 2 gamepad
 private volatile float minForward=.4f,minReverse=.4f,steerMax=1f,step=.14f;
 private FrameLayout root;
 private LinearLayout bar,controls;
 private Button armButton,connectButton,speedButton;
 private ImageButton exit,recButton,photoButton,dualButton,moreButton;
 // Slow is the default for each app launch. Reconnect never re-arms.
 private volatile boolean fastMode;
 private void toggleSpeedMode(){
    if(armed||armPending||mode==1)return;
    disarm();
    fastMode=!fastMode;
    updateSpeedButton();
    worker.execute(()->{
        Session s=session;
        if(s!=null)s.setSpeedMode(fastMode);
    });
 }
 private void updateSpeedButton(){
    if(speedButton==null)return;
    String speedLabel=fastMode?tr("Fast","Быстро"):tr("Slow","Медленно");
    if(!speedLabel.contentEquals(speedButton.getText())||speedButton.getContentDescription()==null){
        speedButton.setText(speedLabel);
        speedButton.setBackground(pill(fastMode?0xd98b541b:0xb51b2938));
        speedButton.setContentDescription(fastMode?tr("Fast speed. Switch to slow when safe","Быстрый режим. Переключить на медленный в SAFE"):tr("Slow speed. Switch to fast when safe","Медленный режим. Переключить на быстрый в SAFE"));
    }
    speedButton.setEnabled(!armed&&!armPending&&mode!=1);
 }
 private TextureView phoneView;
 private PhoneCamera phoneCamera;
 private Capture phoneCapture;
 private volatile Bitmap phoneFrame;
 private volatile int dualMode,recordLayout;
 private boolean frontCamera, cameraPermissionPending;
 private volatile boolean armPending;
 private int pipX=-1,pipY=-1;
 private long phoneSample;
 private void updateButtons(){
    if(connectButton==null||armButton==null)return;
    String connection=wifiRequestFailed&&wanted?tr("Retry","Повторить"):wanted?(videoConfirmed?tr("Disconnect","Отключить"):tr("Cancel","Отмена")):tr("Connect","Подключить");
    if(!connection.contentEquals(connectButton.getText()))connectButton.setText(connection);
    boolean stopping=armed||armPending;
    String label=stopping?"STOP":tr("START","СТАРТ");
    if(!label.contentEquals(armButton.getText())){
        armButton.setText(label);
        armButton.setBackground(pill(stopping?0xe0a13740:0xd024493b));
    }
    if(stopping)armButton.setEnabled(true);
    updateSpeedButton();
 }
 private void describe(View view,String label){
    view.setContentDescription(label);
    if(Build.VERSION.SDK_INT>=26)view.setTooltipText(label);
 }
 private void updateRec(){
    if(recButton==null)return;
    boolean recording=capture.recording()||phoneCapture.recording();
    recButton.setImageResource(recording?R.drawable.ic_record_stop:R.drawable.ic_capture_video);
    recButton.setBackground(pill(recording?0xe09b303a:0xb51b2938));
    describe(recButton,recording?tr("Stop recording","Остановить запись"):tr("Record video","Записать видео"));
 }
 private void updateHudVisibility(){
    bar.setVisibility(mode==1?View.GONE:View.VISIBLE);
    controls.setVisibility(mode==0?View.VISIBLE:View.GONE);
    mediaPanel.setVisibility(mode==1?View.GONE:View.VISIBLE);
    telemetryView.setVisibility(mode!=1&&telemetryEnabled?View.VISIBLE:View.GONE);
    exit.setVisibility(mode==1?View.VISIBLE:View.GONE);
 }
 private void setTelemetryVisible(boolean visible){
    telemetryEnabled=visible;
    getPreferences(0).edit().putBoolean("telemetry",visible).apply();
    updateHudVisibility();
 }
 private void showMore(){
    // Opening a menu must never leave the car moving behind it.
    disarm();
    PopupMenu menu=new PopupMenu(this,moreButton);
    menu.getMenu().add(0,1,0,mode==2?tr("Touch controls","Сенсорные стики"):tr("Gamepad","Геймпад"));
    menu.getMenu().add(0,2,1,telemetryEnabled?tr("Hide diagnostics","Скрыть диагностику"):tr("Show diagnostics","Показать диагностику"));
    menu.getMenu().add(0,3,2,tr("Settings","Настройки"));
    menu.setOnMenuItemClickListener(item->{
        switch(item.getItemId()){
            case 1: changeMode(mode==2?0:2);return true;
            case 2: setTelemetryVisible(!telemetryEnabled);return true;
            case 3: settings();return true;
            default:return false;
        }
    });
    menu.show();
 }
 private void stopRecording(){capture.stop();phoneCapture.stop();}
 private void dualDialog(){disarm();if(capture.recording()||phoneCapture.recording()){Toast.makeText(this,tr("Stop recording first","Сначала остановите запись"),Toast.LENGTH_SHORT).show();return;}new android.app.AlertDialog.Builder(this).setTitle("Dual Camera").setItems(new String[]{"FPV", "FPV + Phone PiP", "Split screen", "Phone + FPV PiP",tr("Switch phone camera","Переключить камеру телефона")},(d,i)->{if(i==4){frontCamera=!frontCamera;if(dualMode!=0)setDual(dualMode);}else setDual(i);}).show();}
 private void setDual(int m){if(m!=0&&checkSelfPermission(android.Manifest.permission.CAMERA)!=android.content.pm.PackageManager.PERMISSION_GRANTED){pendingDual=m;cameraPermissionPending=true;requestPermissions(new String[]{android.Manifest.permission.CAMERA},43);return;}dualMode=m;phoneFrame=null;phoneCamera.stop();phoneView.setVisibility(m==0?View.GONE:View.VISIBLE);layoutDual();if(m!=0)phoneCamera.start(frontCamera);dualButton.setAlpha(m==0?.7f:1f);}
 private int pendingDual;
 private void layoutDual(){int w=root.getWidth(),h=root.getHeight();if(w==0||h==0)return;FrameLayout.LayoutParams a=new FrameLayout.LayoutParams(-1,-1),b=new FrameLayout.LayoutParams(dp(160),dp(100),Gravity.TOP|Gravity.RIGHT);b.topMargin=dp(64);b.rightMargin=dp(12);if(dualMode==2){a.width=w/2;b=new FrameLayout.LayoutParams(w-w/2,h,Gravity.RIGHT);}else if(dualMode==3){a=new FrameLayout.LayoutParams(dp(160),dp(100),Gravity.TOP|Gravity.RIGHT);a.topMargin=dp(64);a.rightMargin=dp(12);b=new FrameLayout.LayoutParams(-1,-1);}image.setTranslationX(0);image.setTranslationY(0);phoneView.setTranslationX(0);phoneView.setTranslationY(0);if(pipX>=0&&(dualMode==1||dualMode==3)){FrameLayout.LayoutParams pip=dualMode==1?b:a;pip.gravity=Gravity.TOP|Gravity.LEFT;pip.leftMargin=Math.max(0,Math.min(w-pip.width,pipX));pip.topMargin=Math.max(0,Math.min(h-pip.height,pipY));pip.rightMargin=0;}image.setLayoutParams(a);phoneView.setLayoutParams(b);if(dualMode==3)image.bringToFront();else phoneView.bringToFront();bar.bringToFront();controls.bringToFront();mediaPanel.bringToFront();telemetryView.bringToFront();connectionOverlay.bringToFront();bar.bringToFront();controls.bringToFront();mediaPanel.bringToFront();telemetryView.bringToFront();exit.bringToFront();}
 private LinearLayout mediaPanel;
 private void samplePhone(){if(dualMode==0||!phoneView.isAvailable())return;long now=android.os.SystemClock.elapsedRealtime();if(now-phoneSample<100)return;phoneSample=now;if(capture.recording()||phoneCapture.recording()){Bitmap b=phoneView.getBitmap(640,480);if(b!=null){phoneFrame=b;if(phoneCapture.recording())phoneCapture.frame(b);}}}
 private void recordFrame(Bitmap fpv){Bitmap p=phoneFrame;if(dualMode==0||recordLayout==1||p==null){capture.frame(fpv);return;}capture.composite(fpv,p,dualMode);}

 private Capture capture;
 private volatile byte[] latestJpeg;
 private android.graphics.drawable.GradientDrawable pill(int color){android.graphics.drawable.GradientDrawable d=new android.graphics.drawable.GradientDrawable();d.setColor(color);d.setCornerRadius(dp(12));d.setStroke(dp(1),0x557c9db5);return d;}
 private volatile long gamepadEvent;
 private volatile int gamepadId=-1;
 private int dp(int n){return (int)(n*getResources().getDisplayMetrics().density);}
 private float gas(float v){return v==0?0:Math.copySign((v>0?minForward:minReverse)+(1-(v>0?minForward:minReverse))*Math.abs(v),v);}
 private float rampGas(float old,float target){if(target==0||old*target<0)return 0;float floor=target>0?minForward:minReverse;if(old==0)return Math.copySign(Math.min(Math.abs(target),floor),target);return old+Math.max(-step,Math.min(step,target-old));}
 private void immersive(){getWindow().getDecorView().setSystemUiVisibility(5894);}
 private void changeMode(int next){if(mode==next)return;disarm();mode=next;gamepadId=-1;updateHudVisibility();connect();}
 private void settings(){disarm();LinearLayout panel=new LinearLayout(this);panel.setOrientation(1);panel.setPadding(dp(16),0,dp(16),0);android.content.SharedPreferences prefs=getPreferences(0);
  Button simulatorSetting=new Button(this);
  simulatorSetting.setText(simulation()?"SIM: "+simulatorHost:tr("Simulator / real car","Симулятор / машинка"));
  simulatorSetting.setOnClickListener(v->simulatorSettings());
  panel.addView(simulatorSetting);
  setting(panel,tr("Forward minimum","Минимум вперёд"),70,Math.round(minForward*100),v->{minForward=v/100f;prefs.edit().putFloat("forward",minForward).apply();});
  setting(panel,tr("Reverse minimum","Минимум назад"),70,Math.round(minReverse*100),v->{minReverse=v/100f;prefs.edit().putFloat("reverse",minReverse).apply();});
  setting(panel,tr("Steering limit","Предел поворота"),100,Math.round(steerMax*100),v->{steerMax=v/100f;prefs.edit().putFloat("steer",steerMax).apply();});
  setting(panel,tr("Acceleration step","Шаг ускорения"),100,Math.round(step*100),v->{step=Math.max(.01f,v/100f);prefs.edit().putFloat("step",step).apply();});
  setting(panel,tr("Stick opacity","Прозрачность стиков"),100,Math.round(controls.getAlpha()*100),v->{controls.setAlpha(Math.max(.15f,v/100f));prefs.edit().putFloat("opacity",controls.getAlpha()).apply();});
  String[] scales={tr("Fill (crop)","Заполнить (обрезка)"),tr("Fit","С пропорциями"),tr("Stretch","Растянуть")};Spinner scale=new Spinner(this);scale.setAdapter(new ArrayAdapter<String>(this,android.R.layout.simple_spinner_dropdown_item,scales));scale.setSelection(prefs.getInt("scale",0));scale.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener(){public void onNothingSelected(android.widget.AdapterView<?> p){} public void onItemSelected(android.widget.AdapterView<?> p,View v,int i,long id){image.setScaleType(i==0?ImageView.ScaleType.CENTER_CROP:i==1?ImageView.ScaleType.FIT_CENTER:ImageView.ScaleType.FIT_XY);prefs.edit().putInt("scale",i).apply();}});panel.addView(scale);
  Switch diagnostic=new Switch(this);diagnostic.setText(tr("Telemetry overlay","Диагностика видео"));diagnostic.setChecked(telemetryEnabled);diagnostic.setOnCheckedChangeListener((v,on)->setTelemetryVisible(on));panel.addView(diagnostic);
  Switch latency=new Switch(this);latency.setText(tr("Wi-Fi Low Latency","Wi-Fi: низкая задержка"));latency.setChecked(lowLatency);latency.setOnCheckedChangeListener((v,on)->{lowLatency=on;prefs.edit().putBoolean("lowLatency",on).apply();worker.execute(this::updateWifiLock);});panel.addView(latency);
  Switch compact=new Switch(this);compact.setText(tr("Compact telemetry","Компактная диагностика"));compact.setChecked(compactTelemetry);compact.setOnCheckedChangeListener((v,on)->{compactTelemetry=on;prefs.edit().putBoolean("compactTelemetry",on).apply();});panel.addView(compact);
  Button reset=new Button(this);reset.setText(tr("Reset session display statistics","Сброс статистики отображения"));reset.setOnClickListener(v->{resetTelemetry.incrementAndGet();telemetryView.setText(tr("Collecting…","Сбор данных…"));});panel.addView(reset);
  Button export=new Button(this);export.setText(tr("Share diagnostics","Экспорт диагностики"));export.setOnClickListener(v->exportDiagnostics());panel.addView(export);
  Switch separate=new Switch(this);separate.setText(tr("Separate camera MP4 files","Отдельные MP4 с камер"));separate.setChecked(recordLayout==1);separate.setEnabled(!capture.recording());separate.setOnCheckedChangeListener((v,on)->{recordLayout=on?1:0;prefs.edit().putInt("recordLayout",recordLayout).apply();});panel.addView(separate);
  bluetoothNotice(panel);
  ScrollView scroll=new ScrollView(this);scroll.addView(panel);new android.app.AlertDialog.Builder(this).setTitle(tr("Settings","Настройки")).setView(scroll).setPositiveButton("OK",null).show();}
 private interface IntChange{void set(int v);}
 private void setting(LinearLayout panel,String name,int max,int value,IntChange change){TextView t=new TextView(this);t.setText(name+": "+value+"%");panel.addView(t);SeekBar b=new SeekBar(this);b.setMax(max);b.setProgress(value);panel.addView(b);b.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener(){public void onStartTrackingTouch(SeekBar s){}public void onStopTrackingTouch(SeekBar s){}public void onProgressChanged(SeekBar s,int v,boolean user){t.setText(name+": "+v+"%");if(user)change.set(v);}});}
 private float axis(float v){float a=Math.abs(v);return a<=.08f?0:Math.copySign(Math.min(1,(a-.08f)/.92f),v);}
 @Override public boolean onGenericMotionEvent(MotionEvent e){if(mode==2&&(e.getSource()&InputDevice.SOURCE_JOYSTICK)==InputDevice.SOURCE_JOYSTICK&&e.getAction()==MotionEvent.ACTION_MOVE){if(gamepadId!=-1&&gamepadId!=e.getDeviceId())return true;gamepadId=e.getDeviceId();gamepadEvent=android.os.SystemClock.elapsedRealtime();steering=armed?axis(e.getAxisValue(MotionEvent.AXIS_X)):0;throttle=armed?axis(-e.getAxisValue(MotionEvent.AXIS_Y)):0;return true;}return super.onGenericMotionEvent(e);}
 @Override public boolean onKeyDown(int key,KeyEvent e){if(mode==2&&key==KeyEvent.KEYCODE_BUTTON_B){disarm();return true;}return super.onKeyDown(key,e);}
 @Override public void onWindowFocusChanged(boolean focus){super.onWindowFocusChanged(focus);focused=focus;if(focus){
        immersive();
    }else{
        Log.w("LHCar", "SAFE: window focus lost");
        disarm();
    }}

 private static float ramp(float old,float target){if(target==0 || old*target<0)return 0;return old+Math.max(-.14f,Math.min(.14f,target-old));}
 private volatile boolean armed, active, focused;
 private final AtomicLong armEpoch=new AtomicLong();
 private volatile int generation;
 private ImageView image;
 private TextView status, telemetryView, connectionOverlay;
 private volatile boolean compactTelemetry;
 private volatile boolean videoConfirmed;
 private final AtomicLong resetTelemetry = new AtomicLong();
 private long appliedReset;
 private void overlay(String message){connectionOverlay.setText(message);connectionOverlay.setVisibility(message.isEmpty()?View.GONE:View.VISIBLE);}
 private void bluetoothNotice(LinearLayout panel){
    TextView note=new TextView(this);note.setText(tr("Bluetooth may interfere with 2.4 GHz video. Turn it off when not using a wireless gamepad.","Bluetooth может мешать видео на 2,4 ГГц. Отключите его, если не используете беспроводной геймпад."));panel.addView(note);
    Button settings=new Button(this);settings.setText(tr("Bluetooth settings","Настройки Bluetooth"));settings.setOnClickListener(v->startActivity(new android.content.Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS)));panel.addView(settings);
 }
 private void exportDiagnostics(){
    android.content.Intent intent=new android.content.Intent(android.content.Intent.ACTION_SEND);
    intent.setType("text/plain");intent.putExtra(android.content.Intent.EXTRA_TEXT,telemetry.export());
    startActivity(android.content.Intent.createChooser(intent,tr("Share diagnostics","Поделиться диагностикой")));
 }
 private volatile boolean telemetryEnabled;
 private final Telemetry telemetry = new Telemetry();
 private ConnectivityManager cm;
 private Network bound; // worker-owned
 private volatile ConnectivityManager.NetworkCallback carRequest;
 private volatile Network requestedNetwork;
 private volatile boolean wifiPromptPending;
 private volatile boolean wifiRequestFailed;
 private static final int WIFI_PERMISSION=42;
 private boolean wifiPermission(){
    String permission=Build.VERSION.SDK_INT>=33?"android.permission.NEARBY_WIFI_DEVICES":"android.permission.ACCESS_FINE_LOCATION";
    if(checkSelfPermission(permission)==android.content.pm.PackageManager.PERMISSION_GRANTED)return true;
    requestPermissions(new String[]{permission},WIFI_PERMISSION);return false;
 }
 @Override public void onRequestPermissionsResult(int code,String[] permissions,int[] results){
    super.onRequestPermissionsResult(code,permissions,results);
    if(code==43){cameraPermissionPending=false;if(results.length>0&&results[0]==android.content.pm.PackageManager.PERMISSION_GRANTED)setDual(pendingDual);}
    if(code==WIFI_PERMISSION&&results.length>0&&results[0]==android.content.pm.PackageManager.PERMISSION_GRANTED)connect();
 }
 private void releaseCarRequest(){
    ConnectivityManager.NetworkCallback cb=carRequest;carRequest=null;requestedNetwork=null;wifiPromptPending=false;
    if(cb!=null)try{cm.unregisterNetworkCallback(cb);}catch(IllegalArgumentException ignored){}
 }
 private void requestCarWifi(int g){
    if(Build.VERSION.SDK_INT<29||carRequest!=null||wifiRequestFailed)return;
    String permission=Build.VERSION.SDK_INT>=33?"android.permission.NEARBY_WIFI_DEVICES":"android.permission.ACCESS_FINE_LOCATION";
    if(checkSelfPermission(permission)!=android.content.pm.PackageManager.PERMISSION_GRANTED){connectionStatus(g,tr("Wi-Fi permission required: press Connect","Нужно разрешение Wi-Fi: нажмите Подключить"));return;}
    android.net.wifi.WifiNetworkSpecifier spec=new android.net.wifi.WifiNetworkSpecifier.Builder().setSsid("LHcar-H5175F").build();
    NetworkRequest req=new NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI).removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).setNetworkSpecifier(spec).build();
    ConnectivityManager.NetworkCallback cb=new ConnectivityManager.NetworkCallback(){
        @Override public void onAvailable(Network n){if(carRequest!=this)return;requestedNetwork=n;wifiPromptPending=false;Log.i("LHCar","Car Wi-Fi available");}
        @Override public void onLost(Network n){if(carRequest!=this)return;if(n.equals(requestedNetwork))requestedNetwork=null;Log.i("LHCar","Car Wi-Fi lost");worker.execute(()->{if(carRequest==this){disarm();closeSession();releaseCarRequest();nextRetry=0;}});}
        @Override public void onUnavailable(){if(carRequest!=this)return;carRequest=null;requestedNetwork=null;wifiPromptPending=false;wifiRequestFailed=true;connectionStatus(g,tr("Wi-Fi unavailable: press Connect to retry","Wi-Fi недоступен: нажмите Подключить"));}
    };
    carRequest=cb;wifiPromptPending=true;
    try{cm.requestNetwork(req,cb,30000);}catch(RuntimeException e){releaseCarRequest();wifiRequestFailed=true;throw e;}
 }

 private String boundSource;
 private volatile boolean wanted;
 private long openedAt;
 private long nextRetry;
 private long controlFaultSince;
 private volatile long frames = -1;
 private String tr(String en,String ru){return java.util.Locale.getDefault().getLanguage().equals("ru")?ru:en;}
 @Override public void onCreate(Bundle b){super.onCreate(b);capture=new Capture(this,message->ui.post(()->{if(!isDestroyed()){Toast.makeText(this,message,Toast.LENGTH_SHORT).show();updateRec();}}));phoneCapture=new Capture(this,message->ui.post(()->{if(!isDestroyed())Toast.makeText(this,message,Toast.LENGTH_SHORT).show();}));getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);cm=getSystemService(ConnectivityManager.class);
  immersive();android.content.SharedPreferences prefs=getPreferences(0);recordLayout=prefs.getInt("recordLayout",0);simulatorHost=prefs.getString("simulatorHost","");if(!simulatorHost.isEmpty()&&!localSimulatorHost(simulatorHost))simulatorHost="";minForward=prefs.getFloat("forward",.4f);minReverse=prefs.getFloat("reverse",.4f);steerMax=prefs.getFloat("steer",1f);step=prefs.getFloat("step",.14f);
  root=new FrameLayout(this);root.setBackgroundColor(0xff000000);root.setMotionEventSplittingEnabled(true);
  image=new ImageView(this);int scale=prefs.getInt("scale",0);image.setScaleType(scale==0?ImageView.ScaleType.CENTER_CROP:scale==1?ImageView.ScaleType.FIT_CENTER:ImageView.ScaleType.FIT_XY);root.addView(image,new FrameLayout.LayoutParams(-1,-1));phoneView=new TextureView(this);root.addView(phoneView,new FrameLayout.LayoutParams(dp(160),dp(100)));phoneView.setVisibility(View.GONE);phoneCamera=new PhoneCamera(this,phoneView);View.OnTouchListener drag=new View.OnTouchListener(){float x,y;public boolean onTouch(View v,MotionEvent e){if(!((dualMode==1&&v==phoneView)||(dualMode==3&&v==image)))return false;if(e.getActionMasked()==MotionEvent.ACTION_DOWN){x=e.getRawX()-v.getX();y=e.getRawY()-v.getY();return true;}if(e.getActionMasked()==MotionEvent.ACTION_MOVE){pipX=Math.max(0,Math.min(root.getWidth()-v.getWidth(),Math.round(e.getRawX()-x)));pipY=Math.max(dp(64),Math.min(root.getHeight()-v.getHeight()-dp(150),Math.round(e.getRawY()-y)));v.setX(pipX);v.setY(pipY);return true;}return true;}};phoneView.setOnTouchListener(drag);image.setOnTouchListener(drag);
  bar=new LinearLayout(this);bar.setOrientation(LinearLayout.HORIZONTAL);bar.setGravity(Gravity.CENTER_VERTICAL);bar.setPadding(dp(6),dp(4),dp(6),dp(4));root.addView(bar,new FrameLayout.LayoutParams(-1,-2,Gravity.TOP));
  LinearLayout buttons=new LinearLayout(this);buttons.setGravity(Gravity.CENTER_VERTICAL);bar.addView(buttons,new LinearLayout.LayoutParams(-2,-2));
  connectButton=toolbarButton(buttons,tr("Connect","Подключить"),100,()->{if(wanted){if(wifiRequestFailed)connect();else disconnect();}else connect();});armButton=toolbarButton(buttons,tr("START","СТАРТ"),78,()->{if(armed||armPending){disarm();return;}Session s=session;if(s!=null&&mode!=1&&armButton.isEnabled()){disarm();
        armPending=true;updateButtons();final long epoch=armEpoch.get();
        worker.execute(()->{
            if(session!=s||!videoConfirmed||!active||!wanted||mode==1||!focused||epoch!=armEpoch.get()){if(epoch==armEpoch.get())disarm();return;}
            actualSteering=actualThrottle=0;
            steering=throttle=0;
            s.setSpeedMode(fastMode);
            s.arm(true);
            if(epoch!=armEpoch.get()||!focused||!active){s.arm(false);return;}
            s.driveAxes(0,0);
            try { armed=new org.json.JSONObject(s.statsJSON()).optBoolean("Armed"); } catch(org.json.JSONException e) { s.arm(false); armed=false; }
            armPending=false;ui.post(this::updateButtons);Log.i("LHCar", "ARM requested: "+s.statsJSON());
        });}});
  armButton.setBackground(pill(0xd024493b));
  speedButton=toolbarButton(buttons,tr("Slow","Медленно"),86,this::toggleSpeedMode);
  status=new TextView(this);status.setTextColor(0xffe6eef7);status.setTextSize(12);status.setGravity(Gravity.CENTER);status.setSingleLine(true);status.setEllipsize(android.text.TextUtils.TruncateAt.END);status.setPadding(dp(8),0,dp(8),0);status.setBackground(pill(0x80101925));status.setText(targetLabel()+"SAFE");FrameLayout stateSlot=new FrameLayout(this);LinearLayout.LayoutParams stateParams=new LinearLayout.LayoutParams(0,dp(40),1);stateParams.setMargins(dp(4),0,dp(4),0);bar.addView(stateSlot,stateParams);stateSlot.addView(status,new FrameLayout.LayoutParams(-2,dp(30),Gravity.CENTER));
  LinearLayout actions=new LinearLayout(this);actions.setGravity(Gravity.CENTER_VERTICAL);bar.addView(actions,new LinearLayout.LayoutParams(-2,-2));
  iconButton(actions,R.drawable.ic_expand,tr("Full-screen FPV","Полноэкранный FPV"),()->changeMode(1));
  moreButton=iconButton(actions,R.drawable.ic_more,tr("More: gamepad, diagnostics, settings","Ещё: геймпад, диагностика, настройки"),this::showMore);
  LinearLayout media=new LinearLayout(this);mediaPanel=media;media.setGravity(Gravity.CENTER);FrameLayout.LayoutParams mp=new FrameLayout.LayoutParams(-2,-2,Gravity.BOTTOM|Gravity.CENTER_HORIZONTAL);mp.bottomMargin=dp(8);root.addView(media,mp);
  photoButton=iconButton(media,R.drawable.ic_capture_photo,tr("Photo","Фото"),()->{if(videoConfirmed&&latestJpeg!=null){capture.photo(latestJpeg);if(dualMode!=0&&phoneView.isAvailable()){Bitmap phoneBitmap=phoneView.getBitmap(640,480);if(phoneBitmap!=null)phoneCapture.photoBitmap(phoneBitmap);}}});
  recButton=iconButton(media,R.drawable.ic_capture_video,tr("Record video","Записать видео"),()->{if(capture.recording()||phoneCapture.recording())stopRecording();else if(videoConfirmed&&latestJpeg!=null){capture.start();if(dualMode!=0&&recordLayout==1)phoneCapture.start();}updateRec();});updateRec();
  dualButton=iconButton(media,R.drawable.ic_dual_camera,tr("Dual camera","Две камеры"),this::dualDialog);dualButton.setAlpha(.7f);

  controls=new LinearLayout(this);controls.setMotionEventSplittingEnabled(true);controls.setAlpha(prefs.getFloat("opacity",.75f));root.addView(controls,new FrameLayout.LayoutParams(-1,dp(150),Gravity.BOTTOM));
  steerStick=new AxisStick(this,true,v->steering=armed?v:0);gasStick=new AxisStick(this,false,v->throttle=armed?v:0);controls.addView(steerStick,new LinearLayout.LayoutParams(dp(150),-1));controls.addView(new View(this),new LinearLayout.LayoutParams(0,1,1));controls.addView(gasStick,new LinearLayout.LayoutParams(dp(150),-1));
  compactTelemetry=prefs.getBoolean("compactTelemetry",true);lowLatency=prefs.getBoolean("lowLatency",false);telemetryEnabled=prefs.getBoolean("telemetry",false);telemetryView=new TextView(this);telemetryView.setTextColor(-1);telemetryView.setTextSize(12);telemetryView.setTypeface(android.graphics.Typeface.MONOSPACE);telemetryView.setBackground(pill(0xb5101925));telemetryView.setPadding(dp(6),dp(4),dp(6),dp(4));FrameLayout.LayoutParams tp=new FrameLayout.LayoutParams(-2,-2,Gravity.TOP|Gravity.LEFT);tp.topMargin=dp(60);tp.leftMargin=dp(8);root.addView(telemetryView,tp);telemetryView.setVisibility(telemetryEnabled?View.VISIBLE:View.GONE);
  connectionOverlay=new TextView(this);connectionOverlay.setTextColor(-1);connectionOverlay.setTextSize(20);connectionOverlay.setGravity(Gravity.CENTER);connectionOverlay.setBackgroundColor(0xbb000000);root.addView(connectionOverlay,new FrameLayout.LayoutParams(-1,-1));overlay(tr("Not connected","Нет подключения"));
  // Keep the controls above the non-interactive stale-video overlay.
  bar.bringToFront();controls.bringToFront();media.bringToFront();telemetryView.bringToFront();armButton.setEnabled(false);
  exit=newImageButton(R.drawable.ic_collapse,tr("Exit full screen","Выйти из полноэкранного режима"),()->changeMode(0));FrameLayout.LayoutParams exitParams=new FrameLayout.LayoutParams(dp(48),dp(48),Gravity.TOP|Gravity.RIGHT);exitParams.topMargin=dp(4);exitParams.rightMargin=dp(6);root.addView(exit,exitParams);updateHudVisibility();setContentView(root);root.addOnLayoutChangeListener((v,l,t,r,bt,ol,ot,or,ob)->{if(r-l!=or-ol||bt-t!=ob-ot)layoutDual();});updateButtons();
  worker.scheduleWithFixedDelay(this::maintainConnection,0,500,TimeUnit.MILLISECONDS);
  worker.scheduleAtFixedRate(()->{try{Session s=session;if(s==null||!active||!armed){actualSteering=actualThrottle=0;return;}if(mode==1)return;if(!new org.json.JSONObject(s.statsJSON()).optBoolean("Armed")){disarm();return;}if(mode==2&&(gamepadId<0||android.os.SystemClock.elapsedRealtime()-gamepadEvent>250)){disarm();return;}if(steering==0 && throttle==0){actualSteering=actualThrottle=0;}actualSteering=steering*steerMax;actualThrottle=rampGas(actualThrottle,gas(throttle));s.driveAxes(actualSteering,actualThrottle);}catch(Exception e){
        Log.e("LHCar", "SAFE: worker exception", e);
        disarm();
    }},0,70,TimeUnit.MILLISECONDS);
  videoWorker.scheduleWithFixedDelay(()->{try{Session s=session;if(s==null||!active)return;String json=s.statsJSON();org.json.JSONObject j=new org.json.JSONObject(json);long n=j.optLong("Frames");boolean a=j.optBoolean("Armed");Bitmap bitmap=null;if(n!=frames){frames=n;byte[] data=s.jpeg();if(data!=null){long start=System.nanoTime();bitmap=BitmapFactory.decodeByteArray(data,0,data.length);telemetry.decoded(System.nanoTime()-start,bitmap!=null);if(bitmap!=null&&session==s)latestJpeg=data;}}if(bitmap!=null){pendingBitmap.set(bitmap);recordFrame(bitmap);}if(appliedReset!=resetTelemetry.get()){appliedReset=resetTelemetry.get();telemetry.reset();}final String metrics=telemetry.sample(s,j,presented.get(),lowLatency);postLatest(()->{if(session!=s||!active)return;Bitmap frame=pendingBitmap.getAndSet(null);if(frame!=null){image.setImageBitmap(frame);presented.incrementAndGet();}long age=j.optLong("FrameAgeMs",-1);boolean fresh=n>0&&age>=0&&age<=500;
    if(fresh&&!videoConfirmed){videoConfirmed=true;Log.i("LHCar","Connected / SAFE: first video confirmed");}
    overlay(fresh?"":n==0?tr("Waiting for video…","Ожидание видео…"):tr("Video interrupted / SAFE","Видео прервано / SAFE"));
    photoButton.setEnabled(fresh);recButton.setEnabled(fresh||capture.recording());if(!fresh&&(capture.recording()||phoneCapture.recording())){stopRecording();updateRec();}samplePhone();if(!capture.recording()&&phoneCapture.recording())phoneCapture.stop();updateButtons();armButton.setEnabled(armed||armPending||a||(videoConfirmed&&wanted&&mode!=1&&j.optBoolean("ControlReady")&&j.optLong("FrameAgeMs",-1)>=0&&j.optLong("FrameAgeMs",-1)<=500));updateHudStatus(j,fresh,a,metrics);});}catch(Exception e){
        Log.e("LHCar", "SAFE: worker exception", e);
        disarm();
    }},0,10,TimeUnit.MILLISECONDS);
 }
 private String lastDiagnostic="";
 private void updateHudStatus(org.json.JSONObject j,boolean fresh,boolean a,String metrics){
    boolean blocked=j.optBoolean("VideoBlocked");
    String error=j.optString("ControlError","");
    if(error.isEmpty())error=j.optString("Error","");
    String state=mode==1?"FPV":a?(blocked?"BLOCKED":"ARMED"):"SAFE";
    String line=targetLabel()+state+(mode==2?" · PAD":"")+
        (!fresh?" · "+tr("No video","Нет видео"):!error.isEmpty()?" · "+tr("Error","Ошибка"):" · "+telemetry.fps());
    if(!line.contentEquals(status.getText()))status.setText(line);
    int color=!fresh||blocked||!error.isEmpty()?0xffffd166:a?0xff65e6b1:0xffe6eef7;
    if(status.getCurrentTextColor()!=color)status.setTextColor(color);
    if(metrics!=null)lastDiagnostic=metrics;
    if(telemetryEnabled){
        String details=(compactTelemetry?telemetry.compact():lastDiagnostic)+"\nFrames: "+j.optLong("Frames")+" | Lost: "+j.optLong("Dropped")+(error.isEmpty()?"":"\n"+error);
        if(!details.contentEquals(telemetryView.getText()))telemetryView.setText(details);
        telemetryView.setTextColor(telemetry.qualityColor());
    }
 }
 private Button toolbarButton(LinearLayout row,String title,int width,Runnable action){
    Button view=new Button(this);
    view.setText(title);view.setTextSize(12);view.setTextColor(0xffedf5ff);view.setAllCaps(false);view.setSingleLine(true);
    view.setMinWidth(0);view.setMinimumWidth(0);view.setPadding(dp(4),0,dp(4),0);
    view.setBackground(pill(0xb51b2938));view.setOnClickListener(v->action.run());
    LinearLayout.LayoutParams params=new LinearLayout.LayoutParams(dp(width),dp(48));params.setMargins(dp(2),0,dp(2),0);row.addView(view,params);
    return view;
 }
 private ImageButton newImageButton(int drawable,String description,Runnable action){
    ImageButton view=new ImageButton(this);
    view.setImageResource(drawable);view.setScaleType(ImageView.ScaleType.CENTER_INSIDE);view.setPadding(dp(12),dp(12),dp(12),dp(12));
    view.setBackground(pill(0xb51b2938));view.setOnClickListener(v->action.run());describe(view,description);
    return view;
 }
 private ImageButton iconButton(LinearLayout row,int drawable,String description,Runnable action){
    ImageButton view=newImageButton(drawable,description,action);
    LinearLayout.LayoutParams params=new LinearLayout.LayoutParams(dp(48),dp(48));params.setMargins(dp(2),0,dp(2),0);row.addView(view,params);
    return view;
 }
 private void disarm(){
        armEpoch.incrementAndGet();armPending=false;
        if(armed){
            Log.w("LHCar", "SAFE: Android disarm",
                new Throwable("Disarm call stack"));
        }
        armed=false;steering=throttle=0;Session s=session;if(s!=null)s.arm(false);ui.post(()->{if(steerStick!=null)steerStick.reset();if(gasStick!=null)gasStick.reset();updateButtons();});}
 private void connect(){
    if(!simulation()&&Build.VERSION.SDK_INT>=29&&!wifiPermission())return;
    wifiRequestFailed=false;
    armButton.setEnabled(false); videoConfirmed=false;overlay(tr("Connecting…","Подключение…")); disarm(); wanted=true;updateButtons();
    final int g=++generation;
    worker.execute(()->{if(g!=generation)return;closeSession();if(simulation())releaseCarRequest();nextRetry=0;maintainConnection();});
 }
 private String sourceFor(Network n){
    NetworkCapabilities c=cm.getNetworkCapabilities(n); LinkProperties p=cm.getLinkProperties(n);
    if(c==null||p==null||!c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))return null;
    for(LinkAddress a:p.getLinkAddresses()){
        if(!(a.getAddress() instanceof Inet4Address))continue;
        String ip=a.getAddress().getHostAddress();
        if(!simulation()){if(ip.startsWith("192.168.18."))return ip;continue;}
        int prefix=a.getPrefixLength();
        if(prefix<=0||prefix>32)continue;
        int mask=-1 << (32-prefix);
        try{int target=ipv4Bits(simulatorHost);int local=ipv4Bits(ip);
            if(target!=local&&(target&mask)==(local&mask))return ip;
        }catch(IllegalArgumentException ignored){}
    }
    return null;
 }
 private void connectionStatus(int g,String message){ui.post(()->{if(g==generation&&wanted){armButton.setEnabled(false);status.setText(targetLabel()+message);overlay(targetLabel()+message);updateButtons();if(wifiRequestFailed)connectButton.setText(tr("Retry","Повторить"));}});}
 private void maintainConnection(){
    if(!active||!wanted)return;
    final int g=generation;
    long now=android.os.SystemClock.elapsedRealtime();
    try {
        if(session!=null){
            org.json.JSONObject j=new org.json.JSONObject(session.statsJSON());
            boolean fault=mode!=1&&!j.optString("ControlError", "").isEmpty();
            if(!fault)controlFaultSince=0;else if(controlFaultSince==0)controlFaultSince=now;
            boolean stale=j.optLong("FrameAgeMs",-1)>2000||(j.optLong("Frames")==0&&now-openedAt>4000);
            boolean changed=bound==null||!java.util.Objects.equals(boundSource,sourceFor(bound));
            if(!changed&&!stale&&!(controlFaultSince!=0&&now-controlFaultSince>=1000))return;
            disarm();closeSession();nextRetry=now+1000;
            connectionStatus(g,tr("Reconnecting / SAFE","Переподключение / SAFE"));
            return;
        }
        if(now<nextRetry)return;
        nextRetry=now+2000;
        Network selected=null;String source=null;
        Network requested=requestedNetwork;
        if(requested!=null){source=sourceFor(requested);if(source!=null)selected=requested;}
        if(selected==null&&carRequest==null)for(Network n:cm.getAllNetworks()){source=sourceFor(n);if(source!=null){selected=n;break;}}
        if(selected==null){
            if(simulation()){connectionStatus(g,tr("Join the same Wi-Fi as the simulator","Подключитесь к Wi-Fi сети ноутбука"));return;}
            if(wifiRequestFailed){connectionStatus(g,tr("Wi-Fi unavailable: press Connect to retry","Wi-Fi недоступен: нажмите Подключить"));return;}
            connectionStatus(g,tr("Waiting for car Wi-Fi","Ожидание Wi-Fi машинки"));requestCarWifi(g);return;
        }
        if(g!=generation||!wanted||!active)return;
        final String host=targetHost();
        Log.i("LHCar","Selected network="+selected+" handle="+selected.getNetworkHandle()+" properties="+cm.getLinkProperties(selected));
        try(java.net.DatagramSocket probe=new java.net.DatagramSocket(null)){
            selected.bindSocket(probe);
            probe.bind(new java.net.InetSocketAddress(source,0));
            probe.connect(new java.net.InetSocketAddress(host,7080));
            Log.i("LHCar","Java UDP probe connected (no packets sent)");
        }
        bound=selected;boundSource=source;
        Session s=Mobile.newSession();
        if(g!=generation||!wanted||!active){closeSession();return;}
        s.setSpeedMode(fastMode);
        s.startOnNetwork(host,source,mode==1,selected.getNetworkHandle());
        if(!active||!wanted||g!=generation){s.stop();closeSession();return;}
        frames=-1;pendingBitmap.set(null);openedAt=android.os.SystemClock.elapsedRealtime();controlFaultSince=0;session=s;updateWifiLock();
        connectionStatus(g,tr("Waiting for video…","Ожидание видео…"));Log.i("LHCar","UDP opened / WAITING_VIDEO");
    }catch(Exception e){disarm();closeSession();nextRetry=android.os.SystemClock.elapsedRealtime()+2000;connectionStatus(g,e.toString());Log.w("LHCar","Reconnect failed",e);}
 }
 private void closeSession(){stopRecording();latestJpeg=null;videoConfirmed=false;Session s=session;session=null;pendingBitmap.set(null);updateWifiLock();if(s!=null){s.arm(false);s.stop();}bound=null;boundSource=null;}
 private void disconnect(){stopRecording();updateRec();wanted=false;++generation;updateButtons();disarm();armButton.setEnabled(false);worker.execute(()->{closeSession();releaseCarRequest();});image.setImageDrawable(null);status.setText(targetLabel()+tr("Disconnected","Отключено"));overlay(targetLabel()+tr("Disconnected","Отключено"));}
 @Override protected void onResume(){super.onResume();active=true;if(dualMode!=0&&phoneCamera!=null)phoneCamera.start(frontCamera);}
 @Override protected void onPause(){active=false;phoneCamera.stop();phoneFrame=null;if(cameraPermissionPending||wifiPromptPending||(wanted&&session==null&&carRequest!=null)){disarm();}else disconnect();super.onPause();}
 @Override protected void onDestroy(){wanted=false;worker.execute(()->{closeSession();releaseCarRequest();});videoWorker.shutdownNow();capture.close();phoneCapture.close();phoneCamera.stop();worker.shutdown();super.onDestroy();}
}
