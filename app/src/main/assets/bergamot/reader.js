'use strict';
let engine, route, serial=0;
const pending=new Map();
function request(name,args,transfer=[]){
    return new Promise((resolve,reject)=>{
        const id=++serial;
        pending.set(id,{resolve,reject});
        engine.postMessage({id,name,args},transfer);
    });
}
async function asset(name){
    const r=await fetch(name,{cache:'no-store'});
    if(!r.ok) throw Error('asset');
    return r.arrayBuffer();
}
async function script(name){
    return URL.createObjectURL(new Blob([await asset(name)],{type:'text/javascript'}));
}
async function start(pairs){
    try {
        const [worker,glue,wasm]=await Promise.all([script('translator-worker.js'),
            script('bergamot-translator-worker.js'),asset('bergamot-translator-worker.wasm')]);
        engine=new Worker(worker);
        engine.onerror=()=>Qingi.failed();
        engine.onmessage=({data})=>{
            const p=pending.get(data.id);
            if(!p)return;
            pending.delete(data.id);
            data.error?p.reject(data.error):p.resolve(data.result);
        };
        await request('initialize',[{cacheSize:0,wasm,glue}],[wasm]);
        URL.revokeObjectURL(worker); URL.revokeObjectURL(glue);
        route=[];
        for(const {from,to,files} of pairs){
            const names=files.vocab?[files.vocab]:[files.srcvocab,files.trgvocab];
            const [model,shortlist,...vocabs]=await Promise.all([files.model,files.lex,...names].map(asset));
            await request('loadTranslationModel',[{from,to},{model,shortlist,vocabs}],[model,shortlist,...vocabs]);
            route.push({from,to});
        }
        Qingi.ready();
    } catch(e){Qingi.failed();}
}
async function run(id,text){
    try {
        const [answer]=await request('translate',[{models:route,texts:[{text,html:false}]}]);
        Qingi.result(id,answer.target.text);
    }catch(e){Qingi.result(id,'');}
}
