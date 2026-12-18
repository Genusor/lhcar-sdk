#!/usr/bin/env python3
"""Optional Android simulator-mode patch for LHCar v0.6.1/0.6.2. Run at repo root."""
from pathlib import Path
import re
import sys

activity=Path("android/app/src/main/java/io/lhcar/fpv/MainActivity.java")
gradle=Path("android/app/build.gradle")
if not activity.is_file() or not gradle.is_file():
    sys.exit("Run from the root of lhcar-sdk.")
source=activity.read_text()
config=gradle.read_text()
if "private volatile String simulatorHost" in source:
    print("Simulator mode is already installed; no changes made.")
    sys.exit(0)

def change(old,new):
    global source
    count=source.count(old)
    if count!=1:
        sys.exit(f"Unexpected MainActivity version: {count} matches for {old[:90]!r}. No changes written.")
    source=source.replace(old,new,1)

# Accept v0.6.1 with the known compile issue or the already fixed v0.6.2.
old_photo="Bitmap b=phoneView.getBitmap(640,480);if(b!=null)phoneCapture.photoBitmap(b);"
new_photo="Bitmap phoneBitmap=phoneView.getBitmap(640,480);if(phoneBitmap!=null)phoneCapture.photoBitmap(phoneBitmap);"
if old_photo in source: change(old_photo,new_photo)
elif new_photo not in source: sys.exit("Unexpected photo handler; no changes written.")

change(" private volatile Session session;",''' private volatile Session session;
 // Empty means physical LHCar; otherwise explicitly selected simulator, never fallback to the car.
 private volatile String simulatorHost="";
 private boolean simulation(){return !simulatorHost.isEmpty();}
 private String targetHost(){return simulation()?simulatorHost:"192.168.18.1";}
 private String targetLabel(){return simulation()?"SIM | ":"";}
 private static int ipv4Bits(String value){
    String[] parts=value.split("\\\\.",-1);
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
 }''')
change('  setting(panel,tr("Forward minimum","Минимум вперёд")', '''  Button simulatorSetting=new Button(this);
  simulatorSetting.setText(simulation()?"SIM: "+simulatorHost:tr("Simulator / real car","Симулятор / машинка"));
  simulatorSetting.setOnClickListener(v->simulatorSettings());
  panel.addView(simulatorSetting);
  setting(panel,tr("Forward minimum","Минимум вперёд")''')
change('recordLayout=prefs.getInt("recordLayout",0);', 'recordLayout=prefs.getInt("recordLayout",0);simulatorHost=prefs.getString("simulatorHost","");if(!simulatorHost.isEmpty()&&!localSimulatorHost(simulatorHost))simulatorHost="";')
change('status.setText(tr("Connect to car Wi-Fi first","Подключитесь к Wi-Fi машинки"));','status.setText(simulation()?targetLabel()+tr("Press Connect","Нажмите Подключить"):tr("Connect to car Wi-Fi first","Подключитесь к Wi-Fi машинки"));')
change('if(Build.VERSION.SDK_INT>=29&&!wifiPermission())return;', 'if(!simulation()&&Build.VERSION.SDK_INT>=29&&!wifiPermission())return;')
change('closeSession();nextRetry=0;maintainConnection();','closeSession();if(simulation())releaseCarRequest();nextRetry=0;maintainConnection();')
change('    for(LinkAddress a:p.getLinkAddresses())if(a.getAddress() instanceof Inet4Address && a.getAddress().getHostAddress().startsWith("192.168.18."))return a.getAddress().getHostAddress();', '''    for(LinkAddress a:p.getLinkAddresses()){
        if(!(a.getAddress() instanceof Inet4Address))continue;
        String ip=a.getAddress().getHostAddress();
        if(!simulation()){if(ip.startsWith("192.168.18."))return ip;continue;}
        int prefix=a.getPrefixLength();
        if(prefix<=0||prefix>32)continue;
        int mask=-1 << (32-prefix);
        try{int target=ipv4Bits(simulatorHost);int local=ipv4Bits(ip);
            if(target!=local&&(target&mask)==(local&mask))return ip;
        }catch(IllegalArgumentException ignored){}
    }''')
change('        if(selected==null){\n            if(wifiRequestFailed)', '''        if(selected==null){
            if(simulation()){connectionStatus(g,tr("Join the same Wi-Fi as the simulator","Подключитесь к Wi-Fi сети ноутбука"));return;}
            if(wifiRequestFailed)''')
change('        Log.i("LHCar","Selected network="+selected', '        if(g!=generation||!wanted||!active)return;\n        final String host=targetHost();\n        Log.i("LHCar","Selected network="+selected')
change('probe.connect(new java.net.InetSocketAddress("192.168.18.1",7080));','probe.connect(new java.net.InetSocketAddress(host,7080));')
change('s.startOnNetwork("192.168.18.1",source,mode==1,selected.getNetworkHandle());','if(g!=generation||!wanted||!active){closeSession();return;}\n        s.startOnNetwork(host,source,mode==1,selected.getNetworkHandle());')
change('status.setText(message);overlay(message);','status.setText(targetLabel()+message);overlay(targetLabel()+message);')
change('status.setText((!fresh?', 'status.setText(targetLabel()+(!fresh?')
# Keep a persistent SIM marker even in FPV-only mode: the emulator camera itself also has a watermark.
change('status.setText(tr("Disconnected","Отключено"));overlay(tr("Disconnected","Отключено"));','status.setText(targetLabel()+tr("Disconnected","Отключено"));overlay(targetLabel()+tr("Disconnected","Отключено"));')
name=re.search(r"\bversionName\s+(['\"])([^'\"]+)\1",config)
code=re.search(r"\bversionCode\s+(\d+)",config)
if not name or not code or name.group(2) not in ("0.6.1","0.6.2"):
    sys.exit("Expected versionName 0.6.1 or 0.6.2; no changes written.")
config=re.sub(r"(\bversionCode\s+)\d+",lambda m:m.group(1)+str(max(16,int(code.group(1))+1)),config,count=1)
config=re.sub(r"(\bversionName\s+)(['\"])[^'\"]+\2",lambda m:m.group(1)+m.group(2)+"0.6.3"+m.group(2),config,count=1)
activity.write_text(source)
gradle.write_text(config)
print("Android simulator mode applied (0.6.3). The real car remains the default. Review git diff and run CI.")
