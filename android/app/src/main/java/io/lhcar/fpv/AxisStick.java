package io.lhcar.fpv;
import android.content.Context;
import android.graphics.*;
import android.view.*;

public final class AxisStick extends View {
 public interface Listener { void change(float value); }
 private final boolean horizontal;
 private final Listener listener;
 private final Paint paint=new Paint(3);
 private float value;
 private int pointer=-1;
 public AxisStick(Context c, boolean horizontal, Listener listener) {
  super(c); this.horizontal=horizontal; this.listener=listener;
  setContentDescription(horizontal?"Steering":"Throttle");
 }
 public void reset(){pointer=-1; update(0);}
 private void update(float v){value=Math.max(-1,Math.min(1,v)); float a=Math.abs(value); listener.change(a<=.08f?0:Math.copySign((a-.08f)/.92f,value)); invalidate();}
 @Override protected void onDraw(Canvas c){super.onDraw(c);float x=getWidth()/2f,y=getHeight()/2f,r=Math.min(x,y)*.85f;
  paint.setStyle(Paint.Style.FILL);paint.setColor(0xb0152232);c.drawCircle(x,y,r,paint);
  paint.setStyle(Paint.Style.STROKE);paint.setStrokeWidth(2);paint.setColor(0xaa9cb9ce);c.drawCircle(x,y,r,paint);c.drawCircle(x,y,r*.76f,paint);
  paint.setStrokeWidth(1);paint.setColor(0x889cb9ce);for(int i=-4;i<=4;i++){float d=i*r*.18f; if(horizontal)c.drawLine(x+d,y-r*.12f,x+d,y+r*.12f,paint);else c.drawLine(x-r*.12f,y+d,x+r*.12f,y+d,paint);}
  paint.setStyle(Paint.Style.FILL);float kx=x+(horizontal?value*r*.72f:0),ky=y+(horizontal?0:-value*r*.72f);paint.setColor(0xff43c6df);c.drawCircle(kx,ky,r*.25f,paint);paint.setColor(0xffe8faff);c.drawCircle(kx,ky,r*.10f,paint);
  paint.setTextAlign(Paint.Align.CENTER);paint.setTextSize(r*.19f);paint.setColor(0xffe8faff);c.drawText(horizontal?"STEER":"THROTTLE",x,y-r*.49f,paint);c.drawText(String.format(java.util.Locale.US,"%+d%%",Math.round(value*100)),x,y+r*.59f,paint);
 }
 @Override public boolean onTouchEvent(android.view.MotionEvent e){int action=e.getActionMasked(),i=e.getActionIndex();
  if(action==MotionEvent.ACTION_CANCEL){reset();return true;}
  if(action==MotionEvent.ACTION_DOWN){pointer=e.getPointerId(i);getParent().requestDisallowInterceptTouchEvent(true);}
  if((action==MotionEvent.ACTION_UP||action==MotionEvent.ACTION_POINTER_UP)&&e.getPointerId(i)==pointer){reset();return true;}
  int p=e.findPointerIndex(pointer);if(p>=0){float r=Math.min(getWidth(),getHeight())*.425f*.72f;if(r>0)update(horizontal?(e.getX(p)-getWidth()/2f)/r:(getHeight()/2f-e.getY(p))/r);}
  return true;
 }
}
