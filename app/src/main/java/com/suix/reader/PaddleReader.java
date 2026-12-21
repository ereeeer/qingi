package com.suix.reader;

import ai.onnxruntime.*;
import java.io.*;
import java.nio.FloatBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.BooleanSupplier;

/** PP-OCRv4 mobile DB detection + CTC recognition. Confined to the OCR worker. */
final class PaddleReader implements AutoCloseable {
    interface Assets { InputStream open(String name) throws IOException; }
    record Line(int left, int top, int right, int bottom, String text) {}
    private final OrtEnvironment env = OrtEnvironment.getEnvironment();
    private final OrtSession detector, reader;
    private final String[] alphabet;
    private static final float[] MEAN = {.485f,.456f,.406f}, STD = {.229f,.224f,.225f};

    PaddleReader(Assets files) throws Exception {
        ArrayList<String> labels = new ArrayList<>();
        labels.add("");
        try (BufferedReader lines = new BufferedReader(new InputStreamReader(files.open("keys.txt"), StandardCharsets.UTF_8))) {
            for (String line; (line = lines.readLine()) != null;) labels.add(line);
        }
        labels.add(" ");
        alphabet = labels.toArray(new String[0]);
        try (OrtSession.SessionOptions options = new OrtSession.SessionOptions()) {
            options.setIntraOpNumThreads(2);
            options.setInterOpNumThreads(1);
            options.setMemoryPatternOptimization(false);
            options.setCPUArenaAllocator(false);
            detector = load(files, "det.onnx", options);
            try { reader = load(files,"rec.onnx", options); }
            catch (Exception | Error failed) { detector.close(); throw failed; }
        }
    }

    private OrtSession load(Assets files,String name,OrtSession.SessionOptions opts) throws Exception {
        try (InputStream in = files.open(name); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[32768];
            for (int n; (n = in.read(buf)) != -1;) out.write(buf,0,n);
            return env.createSession(out.toByteArray(),opts);
        }
    }

    @Override public void close() {
        for (OrtSession s : new OrtSession[]{detector,reader}) {
            try { s.close(); } catch (OrtException ignored) {}
        }
    }

    private FloatBuffer infer(OrtSession session, int[] pixels, int stride, int x0, int y0,
                              int width, int height, int w, int h) throws OrtException {
        float[] data = new float[3*w*h];
        boolean detect = session == detector;
        for (int y=0;y<h;y++) {
            int base = (y0+(int)((y+.5f)*height/h))*stride+x0;
            for (int x=0;x<w;x++) {
                int pixel = pixels[base+(int)((x+.5f)*width/w)];
                for(int c=0;c<3;c++){
                    float value = ((pixel >>> (8*c)) & 255)/255f; // BGR
                    data[(c*h+y)*w+x] = detect ? (value-MEAN[c])/STD[c] : 2*value-1;
                }
            }
        }
        try (OnnxTensor input=OnnxTensor.createTensor(env,FloatBuffer.wrap(data),new long[]{1,3,h,w});
             OrtSession.Result out=session.run(Collections.singletonMap("x",input))) {
            return ((OnnxTensor)out.get(0)).getFloatBuffer();
        }
    }

    static String decode(FloatBuffer scores, String[] labels) {
        if (scores.remaining()%labels.length!=0) return "";
        StringBuilder text=new StringBuilder();
        int last=-1, count=0;
        float total=0;
        while (scores.hasRemaining()) {
            int index=0;
            float best=scores.get();
            for (int i=1;i<labels.length;i++) {
                float value=scores.get();
                if(value>best){best=value;index=i;}
            }
            if(index!=0 && index!=last){
                text.append(labels[index]);
                total+=best;
                count++;
            }
            last=index;
        }
        return count>0 && total/count>=.62f ? text.toString().trim() : "";
    }

    List<Line> read(int[] pixels,int width,int height,BooleanSupplier stale) throws OrtException {
        List<Line> lines=new ArrayList<>();
        if(stale.getAsBoolean()) return lines;
        float scale=Math.min(1f,1216f/Math.max(width,height));
        int w=Math.max(32,32*Math.round(width*scale/32)), h=Math.max(32,32*Math.round(height*scale/32));
        FloatBuffer map=infer(detector,pixels,width,0,0,width,height,w,h);
        if(map.remaining()!=w*h) return lines;
        // Flood the thresholded probability map once; expand the shrunken DB
        // polygons in image coordinates before passing the original crop to CTC.
        int[] queue=new int[w*h];
        int crops=0;
        for(int i=0;i<w*h && crops<64;i++){
            if(map.get(i)<.3f) continue;
            int l=i%w,r=l,t=i/w,b=t,tail=1;
            float sum=map.get(i);
            queue[0]=i;
            map.put(i,0);
            for(int j=0;j<tail;j++){
                int x=queue[j]%w,y=queue[j]/w;
                l=Math.min(l,x);r=Math.max(r,x);t=Math.min(t,y);b=Math.max(b,y);
                for(int v=Math.max(0,y-1);v<=Math.min(h-1,y+1);v++)
                    for(int u=Math.max(0,x-1);u<=Math.min(w-1,x+1);u++){
                        int k=v*w+u;
                        float p=map.get(k);
                        if(p>=.3f){queue[tail++]=k;sum+=p;map.put(k,0);}
                    }
            }
            if(r-l<5 || b-t<2 || tail<16 || sum/tail<.55f || r-l<b-t) continue;
            if(stale.getAsBoolean()) return Collections.emptyList();
            int dx=r-l+1,dy=b-t+1;
            int pad=Math.max(2,Math.round(.76f*dx*dy/(dx+dy)));
            l=Math.max(0,(l-pad)*width/w);r=Math.min(width,(r+pad+1)*width/w);
            t=Math.max(0,(t-pad)*height/h);b=Math.min(height,(b+pad+1)*height/h);
            int rw=Math.min(1280,Math.max(32,Math.round(48f*(r-l)/(b-t))));
            crops++;
            String value=decode(infer(reader,pixels,width,l,t,r-l,b-t,rw,48),alphabet);
            if(!value.isEmpty()) lines.add(new Line(l,t,r,b,value));
        }
        return lines;
    }
}
