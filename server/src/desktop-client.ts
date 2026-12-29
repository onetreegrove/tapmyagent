import type { Command } from "./desktop-service";

type Pending = {resolve:(value:unknown)=>void,reject:(error:Error)=>void};

// Only AGY uses this worker. Never replay an interrupted command, including on worker exit.
export class DesktopClient {
    private worker=new Worker(new URL("./desktop-worker.ts",import.meta.url).href);
    private next=1;
    private pending=new Map<number,Pending>();
    private stopped=false;

    constructor(onWake:()=>void){
        this.worker.onmessage=({data:{id,result,error,wake}})=>{
            if(wake){onWake();return}
            const job=this.pending.get(id);
            this.pending.delete(id);
            if(error!=null)job?.reject(Error(error));
            else job?.resolve(result);
        };
        const fail=()=>{
            this.stopped=true;
            for(const job of this.pending.values())job.reject(Error("AGY 同步服务已停止"));
            this.pending.clear();
        };
        this.worker.onerror=fail;
        this.worker.addEventListener("close",fail);
    }

    dispatch(command:Command | {type:"stop"}){
        if(this.stopped)throw Error("AGY 同步服务已停止");
        if(command.type==="forget"){
            this.worker.postMessage({id:0,command});
            return;
        }
        if(this.pending.size>=96 && command.type!=="stop")throw Error("AGY 服务繁忙，请稍后重试");
        return new Promise<unknown>((resolve,reject)=>{
            const id=this.next++;
            this.pending.set(id,{resolve,reject});
            try{this.worker.postMessage({id,command})}
            catch(e){this.pending.delete(id);reject(e)}
        });
    }

    async close(){
        try{if(!this.stopped)await this.dispatch({type:"stop"})}
        finally{this.worker.terminate()}
    }
}
