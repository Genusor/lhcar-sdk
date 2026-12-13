package io.lhcar.fpv;

import android.content.*;
import android.graphics.Bitmap;
import android.media.*;
import android.os.*;
import android.provider.MediaStore;
import java.io.*;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Media encoding is isolated from the network and control executors. */
final class Capture {
 interface Notice { void show(String message); }
 private final Context context;
 private final Notice notice;
 private final ExecutorService io=Executors.newSingleThreadExecutor();
 private final AtomicBoolean busy=new AtomicBoolean();
 private volatile boolean recording;
 private MediaCodec codec;
 private MediaMuxer muxer;
 private File temp;
 private boolean muxing;
 private int track, width, height;
 private long origin, lastPts;
 Capture(Context c, Notice n){context=c.getApplicationContext();notice=n;}
 boolean recording(){return recording;}
 private String name(String ext){return "LHCar_"+new SimpleDateFormat("yyyyMMdd_HHmmss_SSS",Locale.US).format(new Date())+ext;}
 private void publish(File file,boolean video) throws IOException {
  String filename=name(video?".mp4":".jpg");
  if(Build.VERSION.SDK_INT>=29){
   ContentValues v=new ContentValues();v.put(MediaStore.MediaColumns.DISPLAY_NAME,filename);v.put(MediaStore.MediaColumns.MIME_TYPE,video?"video/mp4":"image/jpeg");v.put(MediaStore.MediaColumns.RELATIVE_PATH,(video?Environment.DIRECTORY_MOVIES:Environment.DIRECTORY_PICTURES)+"/LHCar");v.put(MediaStore.MediaColumns.IS_PENDING,1);
   ContentResolver r=context.getContentResolver();android.net.Uri uri=r.insert(video?MediaStore.Video.Media.EXTERNAL_CONTENT_URI:MediaStore.Images.Media.EXTERNAL_CONTENT_URI,v);if(uri==null)throw new IOException("MediaStore insert failed");
   try(InputStream in=new FileInputStream(file);OutputStream out=r.openOutputStream(uri)){if(out==null)throw new IOException("MediaStore output unavailable");copy(in,out);}catch(Exception e){r.delete(uri,null,null);throw new IOException(e);}
   v.clear();v.put(MediaStore.MediaColumns.IS_PENDING,0);r.update(uri,v,null,null);
  }else{File dir=context.getExternalFilesDir(video?Environment.DIRECTORY_MOVIES:Environment.DIRECTORY_PICTURES);if(dir==null)throw new IOException("Storage unavailable");try(InputStream in=new FileInputStream(file);OutputStream out=new FileOutputStream(new File(dir,filename))){copy(in,out);}}
  notice.show(filename);
 }
 private static void copy(InputStream in,OutputStream out)throws IOException{byte[] b=new byte[65536];int n;while((n=in.read(b))!=-1)out.write(b,0,n);}
 void photo(byte[] jpeg){if(jpeg==null||jpeg.length==0)return;io.execute(()->{File f=null;try{f=File.createTempFile("lhcar-",".jpg",context.getCacheDir());try(OutputStream out=new FileOutputStream(f)){out.write(jpeg);}publish(f,false);}catch(Exception e){notice.show("Photo: "+e.getMessage());}finally{if(f!=null)f.delete();}});}
 synchronized void start(){if(recording)return;recording=true;}
 synchronized void stop(){if(!recording)return;recording=false;io.execute(this::finish);}
 synchronized void frame(Bitmap bitmap){if(!recording||!busy.compareAndSet(false,true))return;long time=System.nanoTime();io.execute(()->{try{encode(bitmap,time);}catch(Exception e){recording=false;notice.show("REC: "+e.getMessage());cleanup();}finally{busy.set(false);}});}
 void photoBitmap(Bitmap b){io.execute(()->{File f=null;try{f=File.createTempFile("lhcar-",".jpg",context.getCacheDir());try(OutputStream out=new FileOutputStream(f)){b.compress(Bitmap.CompressFormat.JPEG,95,out);}publish(f,false);}catch(Exception e){notice.show("Photo: "+e.getMessage());}finally{if(f!=null)f.delete();}});}
 synchronized void composite(Bitmap fpv,Bitmap phone,int mode){if(!recording||!busy.compareAndSet(false,true))return;long time=System.nanoTime();io.execute(()->{Bitmap b=null;try{int w=fpv.getWidth(),h=fpv.getHeight();b=Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888);android.graphics.Canvas c=new android.graphics.Canvas(b);android.graphics.Paint paint=new android.graphics.Paint(3);android.graphics.Rect full=new android.graphics.Rect(0,0,w,h),pip=new android.graphics.Rect(w*2/3,8,w-8,h/3);if(mode==2){c.drawBitmap(fpv,null,new android.graphics.Rect(0,0,w/2,h),paint);c.drawBitmap(phone,null,new android.graphics.Rect(w/2,0,w,h),paint);}else{c.drawBitmap(mode==3?phone:fpv,null,full,paint);c.drawBitmap(mode==3?fpv:phone,null,pip,paint);}encode(b,time);}catch(Exception e){recording=false;notice.show("REC: "+e.getMessage());cleanup();}finally{if(b!=null)b.recycle();busy.set(false);}});}
 private void init(Bitmap b,long time)throws IOException{
  width=b.getWidth();height=b.getHeight();if((width&1)!=0||(height&1)!=0)throw new IOException("Odd video dimensions");origin=time;lastPts=-1;
  temp=File.createTempFile("lhcar-",".mp4",context.getCacheDir());
  MediaFormat f=MediaFormat.createVideoFormat("video/avc",width,height);f.setInteger(MediaFormat.KEY_COLOR_FORMAT,MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);f.setInteger(MediaFormat.KEY_BIT_RATE,2500000);f.setInteger(MediaFormat.KEY_FRAME_RATE,20);f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL,1);
  codec=MediaCodec.createEncoderByType("video/avc");codec.configure(f,null,null,MediaCodec.CONFIGURE_FLAG_ENCODE);codec.start();muxer=new MediaMuxer(temp.getAbsolutePath(),MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
 }
 private static int clamp(int x){return Math.max(0,Math.min(255,x));}
 private static void put(android.media.Image.Plane p,int x,int y,int v){ByteBuffer b=p.getBuffer();b.put(y*p.getRowStride()+x*p.getPixelStride(),(byte)clamp(v));}
 private void encode(Bitmap b,long time)throws IOException{
  if(codec==null)init(b,time);if(b.getWidth()!=width||b.getHeight()!=height)throw new IOException("Video dimensions changed");drain(false);
  int i=codec.dequeueInputBuffer(0);if(i<0)return;android.media.Image img=codec.getInputImage(i);if(img==null)throw new IOException("Encoder does not expose YUV planes");
  int[] pixels=new int[width*height];b.getPixels(pixels,0,width,0,0,width,height);android.media.Image.Plane[] p=img.getPlanes();
  for(int y=0;y<height;y++)for(int x=0;x<width;x++){int c=pixels[y*width+x],r=(c>>16)&255,g=(c>>8)&255,bl=c&255;put(p[0],x,y,((66*r+129*g+25*bl+128)>>8)+16);if((x&1)==0&&(y&1)==0){put(p[1],x/2,y/2,((-38*r-74*g+112*bl+128)>>8)+128);put(p[2],x/2,y/2,((112*r-94*g-18*bl+128)>>8)+128);}}
  long pts=Math.max(lastPts+1,(time-origin)/1000);lastPts=pts;codec.queueInputBuffer(i,0,width*height*3/2,pts,0);drain(false);
 }
 private boolean drain(boolean wait){MediaCodec.BufferInfo info=new MediaCodec.BufferInfo();for(;;){int i=codec.dequeueOutputBuffer(info,wait?10000:0);if(i==MediaCodec.INFO_TRY_AGAIN_LATER)return false;if(i==MediaCodec.INFO_OUTPUT_FORMAT_CHANGED){track=muxer.addTrack(codec.getOutputFormat());muxer.start();muxing=true;continue;}if(i<0)continue;ByteBuffer b=codec.getOutputBuffer(i);if(info.size>0&&(info.flags&MediaCodec.BUFFER_FLAG_CODEC_CONFIG)==0&&muxing&&b!=null){b.position(info.offset);b.limit(info.offset+info.size);muxer.writeSampleData(track,b,info);}codec.releaseOutputBuffer(i,false);if((info.flags&MediaCodec.BUFFER_FLAG_END_OF_STREAM)!=0)return true;}}
 private void finish(){try{if(codec==null)return;long deadline=SystemClock.elapsedRealtime()+3000;int i;do{drain(false);i=codec.dequeueInputBuffer(10000);}while(i<0&&SystemClock.elapsedRealtime()<deadline);if(i<0)throw new IOException("Encoder EOS timeout");codec.queueInputBuffer(i,0,0,lastPts+50000,MediaCodec.BUFFER_FLAG_END_OF_STREAM);while(!drain(true)){if(SystemClock.elapsedRealtime()>deadline)throw new IOException("Encoder drain timeout");}if(muxing){muxer.stop();muxing=false;muxer.release();muxer=null;publish(temp,true);}}catch(Exception e){notice.show("REC: "+e.getMessage());}finally{cleanup();}}
 private void cleanup(){if(codec!=null){try{codec.stop();}catch(Exception ignored){}try{codec.release();}catch(Exception ignored){}codec=null;}if(muxer!=null){try{if(muxing)muxer.stop();}catch(Exception ignored){}try{muxer.release();}catch(Exception ignored){}muxer=null;}muxing=false;if(temp!=null){temp.delete();temp=null;}}
 synchronized void close(){stop();io.shutdown();}
}
