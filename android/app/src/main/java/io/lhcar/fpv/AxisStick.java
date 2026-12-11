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
  paint.setColor(0x66293344);c.drawCircle(x,y,r,paint);paint.setColor(0x9964748b);c.drawLine(horizontal?x-r:x,horizontal?y:y-r,horizontal?x+r:x,horizontal?y:y+r,paint);
  paint.setColor(0xaa60a5fa);c.drawCircle(x+(horizontal?value*r*.72f:0),y+(horizontal?0:-value*r*.72f),r*.25f,paint);
 }
 @Override public boolean onTouchEvent(android.view.MotionEvent e){int action=e.getActionMasked(),i=e.getActionIndex();
  if(action==MotionEvent.ACTION_CANCEL){reset();return true;}
  if(action==MotionEvent.ACTION_DOWN){pointer=e.getPointerId(i);getParent().requestDisallowInterceptTouchEvent(true);}
  if((action==MotionEvent.ACTION_UP||action==MotionEvent.ACTION_POINTER_UP)&&e.getPointerId(i)==pointer){reset();return true;}
  int p=e.findPointerIndex(pointer);if(p>=0){float r=Math.min(getWidth(),getHeight())*.425f*.72f;if(r>0)update(horizontal?(e.getX(p)-getWidth()/2f)/r:(getHeight()/2f-e.getY(p))/r);}
  return true;
 }
}
