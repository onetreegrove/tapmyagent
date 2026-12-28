#!/opt/homebrew/bin/python3.13
import sys,json,os
def msg(**kwargs):
    print(json.dumps({"jsonrpc":"2.0",**kwargs}),flush=True)
s="active"
opts=[dict(id="mode",currentValue="default",options=[dict(name="Plan",value="plan"),dict(name="Default",value="default")])]
def update(kind,**kwargs):
    msg(method="session/update",params=dict(sessionId=s,update=dict(sessionUpdate=kind,**kwargs)))
for line in sys.stdin:
    q=json.loads(line)
    m=q.get("method")
    args=q.get("params")
    if m=="initialize": r=dict(protocolVersion=1)
    elif m=="session/list":
        r=dict(sessions=[dict(sessionId="other",cwd="/",title="hidden"),dict(sessionId="inside",cwd=os.getcwd(),title="local")])
    elif m=="session/new":r=dict(sessionId=s,configOptions=opts)
    elif m=="session/close":r={}
    elif m=="session/load":
        s=args["sessionId"]
        update("user_message_chunk",content={"type":"text","text":"old"})
        r=dict(configOptions=opts)
    elif m=="session/set_config_option":
        opts[0]["currentValue"]=args["value"]
        r=dict(configOptions=opts)
    elif m=="session/prompt":
        turn_id=q["id"]
        update("agent_message_chunk",content={"type":"text","text":"hello "})
        update("agent_message_chunk",content={"type":"text","text":"world"})
        update("tool_call",toolCallId="1",title="demo",status="pending")
        msg(id=987,method="session/request_permission",params=dict(sessionId=s,toolCall=dict(title="demo",rawInput=dict(command="sample")),
            options=[dict(optionId="deny",kind="reject_once",name="Reject"),dict(optionId="yes",kind="allow_once",name="Allow")]))
        continue
    elif m=="session/cancel":
        msg(id=turn_id,result=dict(stopReason="cancelled"))
        continue
    elif q.get("id")==987:
        x=q["result"]["outcome"]
        if x["outcome"]=="cancelled": continue
        update("agent_message_chunk",content={"type":"text","text":"chosen "+x["optionId"]})
        msg(id=turn_id,result=dict(stopReason="end_turn"))
        continue
    else: raise Exception(m)
    msg(id=q["id"],result=r)
