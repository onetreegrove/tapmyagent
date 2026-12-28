import { existsSync, readFileSync } from "node:fs";
import { homedir } from "node:os";
import { join, isAbsolute } from "node:path";

const read=(file:string)=>JSON.parse(readFileSync(file,"utf8"));
const defaults=read(join(import.meta.dir,"../config.json"));
const local=join(import.meta.dir,"../config.local.json");
const settings=existsSync(local)?{...defaults,...read(local)}:defaults;
function path(key:string){
    const value=settings[key];
    if(value.startsWith("~/"))return join(homedir(),value.slice(2));
    if(!isAbsolute(value))throw Error("配置需要绝对路径 "+key);
    return value;
}

export const stateDirectory=join(homedir(),"Library/Application Support/TapMyAgent");
export const {host,port}=settings;
if(typeof host!=="string" || !/^[a-zA-Z0-9.-]+$/.test(host) ||
    !Number.isInteger(port) || port<1 || port>65535)throw Error("网关地址或端口无效");
// A local machine override must never enable an unreviewed desktop layout.
export const desktopVersion:string=defaults.desktopVersion;
export const desktopPlist=path("desktopPlist"), desktopHome=path("desktopHome");
export const node=path("node"), shared=path("shared");

export const tlsDirectory = settings.tlsDirectory ? path("tlsDirectory") : shared;
export const enabledEngines:string[] | undefined=settings.engines;
if(enabledEngines!==undefined && (!Array.isArray(enabledEngines) ||
    enabledEngines.some(id=>typeof id!=="string" || !/^[a-z0-9][a-z0-9_-]{0,63}$/.test(id))))
    throw Error("engines 应为引擎 ID 数组");
