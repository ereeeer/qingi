package com.suix.reader;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import org.json.*;

/** Each direction has its own model, vocabulary and shortlist. Only the
 * pinned files below are ever fetched; no page text is sent to this CDN. */
final class BergamotPacks {
    static final String[] LANGUAGES={"en","zh","ja","ko","fr","de","es"};
    static final String CDN="https://firefox-settings-attachments.cdn.mozilla.net/";
    record Part(String kind,String name,long size,String hash,String location){}
    private static BergamotPacks instance;
    static synchronized BergamotPacks get(Context context) {
        if(instance==null) instance=new BergamotPacks(context.getApplicationContext());
        return instance;
    }

    static List<String> route(String from,String to) {
        if(from.equals(to)||!Arrays.asList(LANGUAGES).containsAll(Arrays.asList(from,to)))
            return Collections.emptyList();
        return "en".equals(from)||"en".equals(to)?Collections.singletonList(from+to):Arrays.asList(from+"en","en"+to);
    }

    private final Map<String,List<Part>> parts=new LinkedHashMap<>();
    private final Set<String> installed=ConcurrentHashMap.newKeySet();
    private final Set<String> pending=new HashSet<>(),failed=new HashSet<>();
    private final ExecutorService io=Executors.newSingleThreadExecutor();
    private final Handler main=new Handler(Looper.getMainLooper());
    private final File root;
    interface Listener { void onChange(boolean progressOnly); }
    private final Set<Listener> listeners=new LinkedHashSet<>();
    private final Map<String,Integer> progress=new HashMap<>();
    void listen(Listener callback){listeners.add(callback);}
    void unlisten(Listener callback){listeners.remove(callback);}
    private void changed(boolean progressOnly){
        for(Listener r:new ArrayList<>(listeners)) r.onChange(progressOnly);
    }
    String status(String p) {
        if(!busy(p)) return error(p)?"失败 · 重试":ready(p)?"已下载 · 删除":"↓  下载";
        Integer pct=progress.get(p);
        return pct==null?"删除中":pct<0?"排队中":pct+"%";
    }
    private BergamotPacks(Context app){
        root=new File(app.getNoBackupFilesDir(),"bergamot-v1");
        try(BufferedReader in=new BufferedReader(new InputStreamReader(
                app.getAssets().open("bergamot/packs.tsv"),StandardCharsets.UTF_8))){
            for(String line;(line=in.readLine())!=null;){
                String[] p=line.split("\t");
                parts.computeIfAbsent(p[0],k->new ArrayList<>()).add(
                        new Part(p[1],p[2],Long.parseLong(p[3]),p[4],p[5]));
            }
        }catch(IOException e){throw new IllegalStateException(e);}
        for(String p:parts.keySet()){
            if(parts.get(p).stream().allMatch(f->file(f).length()==f.size())) installed.add(p);
        }
    }
    // Opposite directions can have identical vocabulary hashes. Each must
    // remain usable if the other is uninstalled.
    static String storageKey(Part f){return f.name()+"-"+f.hash();}
    private File file(Part f){ return new File(root,storageKey(f)); }
    boolean ready(String p){return installed.contains(p);}
    boolean busy(String p){return pending.contains(p);}
    boolean error(String p){return failed.contains(p);}
    boolean complete(String from,String to){
        List<String> r=route(from,to);
        return !r.isEmpty() && installed.containsAll(r);
    }
    long size(String p){long n=0; for(Part f:parts.get(p)) n+=f.size();return n;}
    Set<String> pairs(){return Collections.unmodifiableSet(parts.keySet());}
    String describe(List<String> route) throws JSONException {
        JSONArray models=new JSONArray();
        for(String p:route){
            JSONObject files=new JSONObject();
            for(Part f:parts.get(p))files.put(f.kind(),f.name());
            models.put(new JSONObject().put("from",p.substring(0,2)).put("to",p.substring(2)).put("files",files));
        }
        return models.toString();
    }
    InputStream open(String name,List<String> route)throws IOException{
        for(String p:route) for(Part f:parts.get(p)) if(f.name().equals(name)){
            if(!ready(p)) throw new FileNotFoundException();
            return new FileInputStream(file(f));
        }
        throw new FileNotFoundException();
    }
    void change(String p,boolean remove){
        if(!parts.containsKey(p)||ready(p)!=remove||!pending.add(p))return;
        failed.remove(p);
        if(remove) installed.remove(p);
        else progress.put(p,-1);
        changed(false);
        io.execute(()->{
            boolean success=true;
            try{
                if(!root.isDirectory()&&!root.mkdirs()) throw new IOException();
                long total=size(p), finished=0;
                int[] last={-1};
                for(Part f:parts.get(p)){
                    if(remove) java.nio.file.Files.deleteIfExists(file(f).toPath());
                    else {
                        long before=finished;
                        download(f,bytes->{
                            int pct=(int)Math.min(99,(before+bytes)*100/total);
                            if(pct!=last[0]){
                                last[0]=pct;
                                main.post(()->{progress.put(p,pct); changed(true);});
                            }
                        });
                        finished+=f.size();
                    }
                }
            }catch(Exception ex){ success=false; }
            boolean ok=success;
            main.post(()->{
                pending.remove(p);
                if(ok&&!remove) installed.add(p);
                if(!ok) failed.add(p);
                progress.remove(p);
                changed(false);
            });
        });
    }
    private void download(Part part,java.util.function.LongConsumer notify)throws Exception{
        File dest=file(part);
        notify.accept(0);
        if(dest.length()==part.size())return;
        File temp=new File(root,"partial");
        HttpURLConnection connection=(HttpURLConnection)new URL(CDN+part.location()).openConnection();
        connection.setConnectTimeout(15000);
        connection.setReadTimeout(30000);
        try{
            if(connection.getResponseCode()!=200) throw new IOException();
            try(InputStream input=connection.getInputStream();OutputStream output=new FileOutputStream(temp)){
                copyVerified(input,output,part,notify);
            }
            if(!temp.renameTo(dest))throw new IOException();
        }finally{
            connection.disconnect();
            temp.delete();
        }
    }
    static void copyVerified(InputStream in,OutputStream out,Part part,java.util.function.LongConsumer notify)throws Exception{
        MessageDigest digest=MessageDigest.getInstance("SHA-256");
        long total=0;
        byte[] buf=new byte[65536];
        for(int n;(n=in.read(buf))!=-1;){
            total+=n;
            if(total>part.size())throw new IOException("Excess data");
            digest.update(buf,0,n);
            out.write(buf,0,n);
            notify.accept(total);
        }
        StringBuilder hex=new StringBuilder();
        for(byte b:digest.digest())hex.append(String.format(Locale.ROOT,"%02x",b&255));
        if(total!=part.size()||!hex.toString().equals(part.hash()))throw new IOException("Model checksum");
    }
}
