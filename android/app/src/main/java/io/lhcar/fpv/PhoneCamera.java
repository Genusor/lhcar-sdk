package io.lhcar.fpv;

import android.app.Activity;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.*;
import android.os.*;
import android.view.*;
import android.util.Log;

/** Camera2 preview, independent of the FPV network and driving threads. */
final class PhoneCamera {
 private final Activity activity;
 private final TextureView view;
 private final Handler main=new Handler(Looper.getMainLooper());
 private CameraDevice device;
 private CameraCaptureSession session;
 private Surface surface;
 private int epoch;
 private boolean enabled,front;
 PhoneCamera(Activity a,TextureView v){activity=a;view=v;v.setSurfaceTextureListener(new TextureView.SurfaceTextureListener(){
 public void onSurfaceTextureAvailable(SurfaceTexture t,int w,int h){open();}
 public void onSurfaceTextureSizeChanged(SurfaceTexture t,int w,int h){}
 public boolean onSurfaceTextureDestroyed(SurfaceTexture t){release();return true;}
 public void onSurfaceTextureUpdated(SurfaceTexture t){}
 });}
 void start(boolean f){stop();enabled=true;front=f;open();}
 void stop(){enabled=false;release();}
 private void release(){epoch++;if(session!=null){session.close();session=null;}if(device!=null){device.close();device=null;}if(surface!=null){surface.release();surface=null;}}
 private void fail(Exception e){Log.e("LHCar","Phone camera",e);stop();android.widget.Toast.makeText(activity,"Phone camera: "+e.getMessage(),android.widget.Toast.LENGTH_SHORT).show();}
 @android.annotation.SuppressLint("MissingPermission") private void open(){if(!enabled||!view.isAvailable()||device!=null)return;final int g=++epoch;try{
 CameraManager m=activity.getSystemService(CameraManager.class);String id=null;CameraCharacteristics chars=null;
 for(String candidate:m.getCameraIdList()){CameraCharacteristics c=m.getCameraCharacteristics(candidate);Integer facing=c.get(CameraCharacteristics.LENS_FACING);if(facing!=null&&facing==(front?CameraCharacteristics.LENS_FACING_FRONT:CameraCharacteristics.LENS_FACING_BACK)){id=candidate;chars=c;break;}}
 if(id==null)throw new IllegalStateException("Camera unavailable");
 android.util.Size[] sizes=chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP).getOutputSizes(SurfaceTexture.class);android.util.Size best=sizes[0];for(android.util.Size s:sizes)if(Math.abs(s.getWidth()-640)+Math.abs(s.getHeight()-480)<Math.abs(best.getWidth()-640)+Math.abs(best.getHeight()-480))best=s;
 view.getSurfaceTexture().setDefaultBufferSize(best.getWidth(),best.getHeight());
 m.openCamera(id,new CameraDevice.StateCallback(){public void onOpened(CameraDevice d){if(g!=epoch||!enabled){d.close();return;}device=d;try{surface=new Surface(view.getSurfaceTexture());CaptureRequest.Builder r=d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);r.addTarget(surface);d.createCaptureSession(java.util.Collections.singletonList(surface),new CameraCaptureSession.StateCallback(){public void onConfigured(CameraCaptureSession s){if(g!=epoch){s.close();return;}session=s;try{s.setRepeatingRequest(r.build(),null,main);}catch(Exception e){fail(e);}}public void onConfigureFailed(CameraCaptureSession s){s.close();if(g==epoch)fail(new IllegalStateException("Camera configuration failed"));}},main);}catch(Exception e){fail(e);}}
 public void onDisconnected(CameraDevice d){d.close();if(g==epoch)fail(new IllegalStateException("Camera disconnected"));}public void onError(CameraDevice d,int error){d.close();if(g==epoch)fail(new IllegalStateException("Camera error "+error));}},main);
 }catch(Exception e){fail(e);}}
}
