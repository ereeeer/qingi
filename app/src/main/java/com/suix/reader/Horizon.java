package com.suix.reader;

import android.content.Context;
import android.graphics.*;
import android.view.View;

/** A small dusk landscape for the reading switch. */
final class Horizon extends View {
    private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    Horizon(Context c) { super(c); setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO); }
    @Override protected void onDraw(Canvas c) {
        float w=getWidth(), h=getHeight();
        path.reset();
        float radius = 24 * getResources().getDisplayMetrics().density;
        path.addRoundRect(0,0,w,h,radius,radius,Path.Direction.CW);
        c.clipPath(path);
        p.setShader(new LinearGradient(0,0,w,h,0xff153637,0xff477777, Shader.TileMode.CLAMP));
        c.drawPaint(p);
        p.setShader(null);
        float s = Math.min(w/330f,h/155f);
        c.translate(w-330*s,h-155*s);
        c.scale(s,s);
        p.setColor(0x18ffe6a7);
        c.drawCircle(267,59,51,p);
        c.drawCircle(267,59,38,p);
        p.setColor(0xffffd297);
        c.drawCircle(267,59,26,p);
        ridge(c,0xff528682, 150,112,205,77,214,80,239,66,263,81,298,52,332,72);
        ridge(c,0xff326565, 90,92,132,82,165,94,201,71,240,94,270,87,310,67,340,82);
        ridge(c,0xff244e51, 50,105,120,96,172,117,212,97,258,109,306,89,340,95);
        p.setColor(0xff73afa1); c.drawRect(0,110,335,160,p);
        for(int i=0;i<9;i++){
            p.setColor(0x88ffe5a6);
            float x=267+(float)Math.sin(i*8)*5;
            c.drawRoundRect(x-12+i,111+3*i,x+10-i,112+3*i,1,1,p);
        }
        ridge(c,0xff16383c,-5,91,77,82,140,101,191,104,241,122,186,126,105,160);
        ridge(c,0xff102c32,175,158,270,137,305,130,277,123,320,111,340,104);
        p.setStrokeWidth(1.4f);
        for(int i=0;i<3;i++){
            float x=213+i*11,y=39-i*6+(i==2?9:0);
            c.drawLine(x-4,y-2,x,y,p); c.drawLine(x,y,x+4,y-3,p);
        }
        p.setShader(new LinearGradient(0,0,237,0,0xff163638,0x00163638, Shader.TileMode.CLAMP));
        c.drawRect(-5,-200,240,160,p);
        p.setShader(null);
    }
    private void ridge(Canvas c,int color,float... pts){
        path.reset(); path.moveTo(pts[0],160);
        for(int i=0;i<pts.length;i+=2) path.lineTo(pts[i],pts[i+1]);
        path.lineTo(pts[pts.length-2],160); path.close();
        p.setColor(color); c.drawPath(path,p);
    }
}
