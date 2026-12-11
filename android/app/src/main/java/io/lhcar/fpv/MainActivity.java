package io.lhcar.fpv;

import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.net.*;
import android.view.*;
import android.widget.*;
import java.util.concurrent.*;
import java.net.Inet4Address;
import mobile.Mobile;
import mobile.Session;

public class MainActivity extends Activity {
 private final ScheduledExecutorService worker = Executors.newSingleThreadScheduledExecutor();
 private final Handler ui = new Handler(Looper.getMainLooper());
 private volatile Session session;
 private volatile float steering, throttle;
 private float actualSteering, actualThrottle;
 private AxisStick steerStick, gasStick;
 private volatile boolean analogMode;
 private static float ramp(float old,float target){if(target==0 || old*target<0)return 0;return old+Math.max(-.14f,Math.min(.14f,target-old));}
 private volatile boolean armed, active;
 private volatile int generation;
 private ImageView image;
 private TextView status;
 private ConnectivityManager cm;
 private Network bound;
 private long frames = -1;
 private String tr(String en,String ru){return java.util.Locale.getDefault().getLanguage().equals("ru")?ru:en;}
 @Override public void onCreate(Bundle b){super.onCreate(b);getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);cm=getSystemService(ConnectivityManager.class);
  LinearLayout root=new LinearLayout(this);root.setOrientation(LinearLayout.VERTICAL);root.setPadding(12,12,12,12);
  status=new TextView(this);status.setText(tr("Connect to car Wi-Fi first","Сначала подключитесь к Wi-Fi машинки"));root.addView(status);
  LinearLayout bar=new LinearLayout(this);root.addView(bar);button(bar,tr("Connect","Подключить"),()->connect());button(bar,tr("Arm","Разрешить"),()->{Session s=session;if(s!=null){steerStick.reset();gasStick.reset();s.arm(true);armed=true;}});button(bar,"STOP",this::disarm);button(bar,tr("Disconnect","Отключить"),this::disconnect);
  image=new ImageView(this);image.setScaleType(ImageView.ScaleType.FIT_CENTER);root.addView(image,new LinearLayout.LayoutParams(-1,0,1));
  LinearLayout controls=new LinearLayout(this);controls.setMotionEventSplittingEnabled(true);root.addView(controls,new LinearLayout.LayoutParams(-1,(int)(120*getResources().getDisplayMetrics().density)));
  steerStick=new AxisStick(this,true,v->steering=armed?v:0);gasStick=new AxisStick(this,false,v->throttle=armed?v:0);
  controls.addView(steerStick,new LinearLayout.LayoutParams(0,-1,1));
  Switch mode=new Switch(this);mode.setText(tr("Experimental analog","Плавный режим (тест)"));mode.setOnCheckedChangeListener((buttonView,isChecked)->{disarm();analogMode=isChecked;});controls.addView(mode,new LinearLayout.LayoutParams(0,-1,1));
  controls.addView(gasStick,new LinearLayout.LayoutParams(0,-1,1));setContentView(root);
  worker.scheduleAtFixedRate(()->{try{Session s=session;if(s==null||!active||!armed){actualSteering=actualThrottle=0;return;}if(analogMode){actualSteering=ramp(actualSteering,steering);actualThrottle=ramp(actualThrottle,throttle);s.driveAxes(actualSteering,actualThrottle);}else{float x=steering,y=throttle;s.drive(Math.abs(x)<.15f&&Math.abs(y)<.15f?"neutral":Math.abs(x)>Math.abs(y)?(x<0?"left":"right"):(y<0?"backward":"forward"));}}catch(Exception e){disarm();}},0,70,TimeUnit.MILLISECONDS);
  worker.scheduleWithFixedDelay(()->{try{Session s=session;if(s==null||!active)return;String json=s.statsJSON();org.json.JSONObject j=new org.json.JSONObject(json);long n=j.optLong("Frames");boolean a=j.optBoolean("Armed");if(!a){armed=false;steering=throttle=0;}Bitmap bitmap=null;if(n!=frames){frames=n;byte[] data=s.jpeg();if(data!=null)bitmap=BitmapFactory.decodeByteArray(data,0,data.length);}final Bitmap frame=bitmap;ui.post(()->{if(session!=s||!active)return;if(frame!=null)image.setImageBitmap(frame);status.setText("Frames: "+n+" | Lost: "+j.optLong("Dropped")+" | "+(a?"ARMED":"SAFE"));});}catch(Exception e){disarm();}},0,50,TimeUnit.MILLISECONDS);
 }
 private void button(LinearLayout row,String title,Runnable r){Button b=new Button(this);b.setText(title);b.setOnClickListener(v->r.run());row.addView(b,new LinearLayout.LayoutParams(0,-2,1));}
 private void disarm(){armed=false;steering=throttle=0;Session s=session;if(s!=null)s.arm(false);ui.post(()->{if(steerStick!=null)steerStick.reset();if(gasStick!=null)gasStick.reset();});}
 private void connect(){disarm();final int g=++generation;worker.execute(()->{closeSession();if(!active||g!=generation)return;try{String source=null;Network selected=null;for(Network n:cm.getAllNetworks()){NetworkCapabilities c=cm.getNetworkCapabilities(n);LinkProperties p=cm.getLinkProperties(n);if(c==null||p==null||!c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))continue;for(LinkAddress a:p.getLinkAddresses()){if(a.getAddress() instanceof Inet4Address && a.getAddress().getHostAddress().startsWith("192.168.18.")){selected=n;source=a.getAddress().getHostAddress();break;}}if(selected!=null)break;}if(selected==null)throw new Exception(tr("Car Wi-Fi not found","Wi-Fi машинки не найден"));if(!cm.bindProcessToNetwork(selected))throw new Exception("Network binding failed");bound=selected;Session s=Mobile.newSession();s.start("192.168.18.1",source);if(!active||g!=generation){s.stop();closeSession();return;}frames=-1;session=s;}catch(Exception e){closeSession();ui.post(()->status.setText(e.toString()));}});}
 private void closeSession(){Session s=session;session=null;if(s!=null){s.arm(false);s.stop();}if(bound!=null){cm.bindProcessToNetwork(null);bound=null;}}
 private void disconnect(){++generation;disarm();worker.execute(this::closeSession);image.setImageDrawable(null);status.setText(tr("Disconnected","Отключено"));}
 @Override protected void onResume(){super.onResume();active=true;}
 @Override protected void onPause(){active=false;disconnect();super.onPause();}
 @Override protected void onDestroy(){worker.shutdown();super.onDestroy();}
}
