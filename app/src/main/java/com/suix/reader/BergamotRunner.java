package com.suix.reader;

import android.annotation.SuppressLint;
import android.content.Context;
import android.os.*;
import android.webkit.*;
import java.io.*;
import java.util.*;
import java.util.function.Consumer;
import org.json.JSONObject;

/** A private, non-navigable WebView hosts a local Web Worker. All fetches
 * resolve to pinned files; the visible application never navigates here. */
final class BergamotRunner {
    private static final String BASE="https://qingi.invalid/";
    private final Handler main=new Handler(Looper.getMainLooper());
    private WebView view;
    private Consumer<String> reply;
    private Runnable failure;
    private int serial;
    private boolean closed;
    private final Runnable expired=this::fail;

    @SuppressLint("SetJavaScriptEnabled")
    void start(Context context,List<String> route,Runnable loaded,Runnable failed){
        failure=failed;
        Context app=context.getApplicationContext();
        BergamotPacks packs=BergamotPacks.get(app);
        try{
            String json=packs.describe(route);
            view=new WebView(app);
            WebSettings settings=view.getSettings();
            settings.setAllowContentAccess(false);
            settings.setAllowFileAccess(false);
            settings.setCacheMode(WebSettings.LOAD_NO_CACHE);
            settings.setJavaScriptEnabled(true);
            view.addJavascriptInterface(new Object(){
                @JavascriptInterface public void ready(){
                    main.post(()->{if(!closed){ main.removeCallbacks(expired);loaded.run(); }});
                }
                @JavascriptInterface public void failed(){main.post(BergamotRunner.this::fail);}
                @JavascriptInterface public void result(int id,String value){
                    main.post(()->{
                        if(closed||id!=serial||reply==null)return;
                        main.removeCallbacks(expired);
                        Consumer<String> receiver=reply;
                        reply=null;
                        receiver.accept(value);
                    });
                }
            },"Qingi");
            view.setWebViewClient(new WebViewClient(){
                @Override public boolean shouldOverrideUrlLoading(WebView v,WebResourceRequest r){return true;}
                @Override public WebResourceResponse shouldInterceptRequest(WebView v,WebResourceRequest req){
                    String url=req.getUrl().toString();
                    if(!url.startsWith(BASE))return denied();
                    String file=url.substring(BASE.length());
                    try{
                        String type=switch(file){
                            case "index.html" -> "text/html";
                            case "reader.js","translator-worker.js","bergamot-translator-worker.js" -> "text/javascript";
                            case "bergamot-translator-worker.wasm" -> "application/wasm";
                            default -> null;
                        };
                        if(type!=null)return new WebResourceResponse(type,"UTF-8",app.getAssets().open("bergamot/"+file));
                        return new WebResourceResponse("application/octet-stream",null,packs.open(file,route));
                    }catch(IOException missing){return denied();}
                }
                private WebResourceResponse denied(){
                    return new WebResourceResponse("text/plain","UTF-8",403,"Forbidden",Collections.emptyMap(),null);
                }
                @Override public void onPageFinished(WebView v,String url){
                    if(!closed && (BASE+"index.html").equals(url))v.evaluateJavascript("start("+json+")",null);
                }
                @Override public boolean onRenderProcessGone(WebView v,RenderProcessGoneDetail detail){
                    fail();return true;
                }
            });
            main.postDelayed(expired,45000);
            view.loadUrl(BASE+"index.html");
        }catch(Exception | LinkageError unavailable){main.post(this::fail);}
    }
    void translate(String text,Consumer<String> done){
        if(closed||reply!=null)throw new IllegalStateException();
        reply=done;
        main.postDelayed(expired,30000);
        String encoded=JSONObject.quote(text).replace("\u2028","\\u2028").replace("\u2029","\\u2029");
        view.evaluateJavascript("run("+(++serial)+","+encoded+")",null);
    }
    private void fail(){
        if(closed)return;
        close();
        failure.run();
    }
    void close(){
        closed=true;
        reply=null;
        main.removeCallbacks(expired);
        if(view!=null){
            view.destroy();
            view=null;
        }
    }
}
