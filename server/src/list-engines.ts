import { Engines } from "./engines";
import { builtins } from "./builtins";

const registry=new Engines(builtins());
for(const role of ["operator","viewer"] as const){
    const engines=await registry.list({role,id:"local-inspection",created:0});
    console.log(role,engines.length ? "" : "· 暂无可用引擎");
    for(const entry of engines){
        console.log(" ",entry.name,"("+entry.id+")",entry.status,entry.capabilities.join(", "));
    }
}
