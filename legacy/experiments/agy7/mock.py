#!/opt/homebrew/bin/python3.13
import sys,json,os,uuid
def msg(**kwargs):
    print(json.dumps({"jsonrpc":"2.0",**kwargs}),flush=True)
def update(s,kind,**kwargs):
    msg(method="session/update",params=dict(sessionId=s,update=dict(sessionUpdate=kind,**kwargs)))
def opts(v):
    return [dict(id="mode",currentValue=v,options=[dict(name="Plan",value="plan"),dict(name="Default",value="default")])]
pending={}
for line in sys.stdin:
    q=json.loads(line)
    m=q.get("method")
    a=q.get("params",{})
    s=a.get('sessionId')
    if m=="initialize":r=dict(protocolVersion=1,agentCapabilities=dict(sessionCapabilities=dict(list={},fork={})))
    elif m=="session/list":
        r=dict(sessions=[dict(sessionId="other",cwd="/",title="hidden"),dict(sessionId="inside",cwd=os.path.join(os.getcwd(),"work","a"),title="local")])
    elif m in ("session/new","session/fork"):r=dict(sessionId=str(uuid.uuid4()),configOptions=opts("default"))
    elif m=="session/close":r={}
    elif m=="session/load":
        update(s,"user_message_chunk",content={"type":"text","text":"old"})
        update(s,"agent_message_chunk",content={"type":"text","text":"reply"})
        r=dict(sessionId=s,configOptions=opts("default"))
    elif m=="session/set_config_option":
        r=dict(configOptions=opts(a["value"]))
    elif m=="session/prompt":
        if a["prompt"][0].get("text")=="steer":
            msg(id=q['id'],result=dict(stopReason="end_turn"))
            continue
        key=str(uuid.uuid4())
        pending[key]=(s,q["id"])
        update(s,"agent_message_chunk",content={"type":"text","text":"hello "})
        update(s,"agent_message_chunk",content={"type":"text","text":"world"})
        update(s,"tool_call",toolCallId="1",title="demo",status="pending")
        update(s,"tool_call_update",toolCallId="1",status="completed",content=[dict(type="diff",path="demo",oldText="foo",newText="bar")])
        msg(id=key,method="session/request_permission",params=dict(sessionId=s,toolCall=dict(title="demo",rawInput=dict(command="sample")),
            options=[dict(optionId="deny",kind="reject_once",name="Reject"),dict(optionId="yes",kind="allow_once",name="Allow")]))
        continue
    elif m=="session/cancel":
        for sid,turn in pending.values():
            if s==sid:msg(id=turn,result=dict(stopReason="cancelled"))
        continue
    elif q.get("id") in pending:
        s,turn=pending.pop(q["id"])
        x=q["result"]["outcome"]
        if x["outcome"]=="cancelled":continue
        update(s,"agent_message_chunk",content={"type":"text","text":"chosen "+x["optionId"]})
        msg(id=turn,result=dict(stopReason="end_turn"))
        continue
    else: raise Exception(m)
    msg(id=q["id"],result=r)
