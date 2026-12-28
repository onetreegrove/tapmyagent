import { Database } from "bun:sqlite";
import { randomBytes, createHash } from "node:crypto";

const fresh=(n:number)=>randomBytes(n).toString("hex");
const digest=(s:string)=>createHash("sha256").update(s).digest("hex");
export type Device={id:string,role:"viewer"|"operator",created:number};
export class Registry {
    db:Database;
    constructor(path:string) {
        this.db=new Database(path,{create:true,readwrite:true});
        this.db.exec("PRAGMA busy_timeout=1000; CREATE TABLE IF NOT EXISTS pairing(hash TEXT PRIMARY KEY, role TEXT, expires INTEGER);"+
          "CREATE TABLE IF NOT EXISTS device(id TEXT PRIMARY KEY, hash TEXT UNIQUE, role TEXT, created INTEGER)");
    }
    issue(role:Device["role"],now=Date.now()){
        if(role!=="viewer"&&role!=="operator")throw Error("无效权限");
        const code=fresh(16);
        this.db.transaction(()=>{
            this.db.run("DELETE FROM pairing");
            this.db.run("INSERT INTO pairing VALUES(?,?,?)",[digest(code),role,now+300000]);
        }).immediate();
        return code;
    }
    valid(code:string){
        return !!this.db.query("SELECT 1 FROM pairing WHERE hash=? AND expires>?").get(digest(code),Date.now());
    }
    claim(code:string){
        return this.db.transaction(()=>{
            const row=this.db.query("DELETE FROM pairing WHERE hash=? AND expires>? RETURNING role").get(digest(code),Date.now()) as Device|null;
            if(!row)throw Error("配对码已使用或过期");
            const token=fresh(32),id=fresh(8);
            this.db.run("INSERT INTO device VALUES(?,?,?,?)",[id,digest(token),row.role,Date.now()]);
            return {id,token,role:row.role};
        }).immediate();
    }
    find(token:string){
        return this.db.query<Device,[string]>("SELECT id,role,created FROM device WHERE hash=?").get(digest(token));
    }
    devices(){return this.db.query<Device,[]>("SELECT id,role,created FROM device ORDER BY created").all()}
    revoke(id:string){return this.db.run("DELETE FROM device WHERE id=?",[id]).changes===1}
}
