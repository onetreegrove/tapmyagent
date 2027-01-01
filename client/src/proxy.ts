export type Auth = "none" | "basic" | "bearer" | "password" | "key";
export type Route = {
  id: string;
  name: string;
  address: string;
  auth: Auth;
  username: string;
  fingerprint: string;
  localDns: boolean;
  hasHeaders: boolean;
  hasKey: boolean;
  hasSecret: boolean;
  bound: string[];
  saved: boolean;
};
export type Routes = { current: string | null; rows: Route[] };
export type Report = {
  ms: number;
  version?: string;
  uptime?: number;
  engines?: { name: string; id: string; status: string; supported: boolean }[];
};
export const methods: Record<string, Auth[]> = {
  http: ["none", "basic", "bearer"],
  https: ["none", "basic", "bearer"],
  socks5: ["none", "password"],
  ssh: ["password", "key"],
};
export const authLabels = {
  none: "无认证",
  basic: "Basic 用户名与密码",
  bearer: "Bearer 令牌",
  password: "用户名与密码",
  key: "SSH 私钥",
};
export const guidance: Record<string, string> = {
  proxyAuth: "检查代理凭据和认证方式。修改后再检测，连接不会回退到直连。",
  proxyTrust: "停止连接。请向代理管理员核对证书、域名或主机指纹。",
  proxy: "检查代理地址、端口、DNS 和目标转发权限。",
  network: "检查手机网络、局域网权限、Mac 防火墙及网关监听地址。",
  certificate:
    "停止连接。请在 Mac 上核对网关域名和公开证书，确认轮换后再重新配对。",
  revoked: "授权已失效，请先在 Mac 核对设备和未完成的任务，再重新配对。",
  denied: "请核对当前配对角色和 Mac 端开放的引擎。",
  service: "请检查 Mac 上的网关进程和可用连接数。",
  configuration: "请核对连接参数和客户端、网关的协议版本。",
};
export function uptime(value: number) {
  return value < 60
    ? value + " 秒"
    : value < 3600
      ? Math.floor(value / 60) + " 分钟"
      : Math.floor(value / 3600) +
        " 小时 " +
        Math.floor((value % 3600) / 60) +
        " 分钟";
}
export function editor(v?: Route) {
  const split = v?.address.indexOf("://") ?? -1;
  return {
    name: v?.name ?? "",
    protocol: split > 0 ? v!.address.slice(0, split) : "https",
    host: v?.address.slice(split + 3).replace(/\/$/, "") ?? "",
    auth: v?.auth ?? ("none" as Auth),
    username: v?.username ?? "",
    fingerprint: v?.fingerprint ?? "",
    localDns: v?.localDns ?? false,
    secret: "",
    headers: "",
    replaceHeaders: false,
    privateKey: "",
    clearSecret: false,
  };
}
export function payload(d: ReturnType<typeof editor>) {
  const {
    protocol,
    host,
    auth,
    name,
    username,
    secret,
    localDns,
    fingerprint,
    headers,
    replaceHeaders,
    clearSecret,
    privateKey,
  } = d;
  if (
    !methods[protocol]?.includes(auth) ||
    !host.trim() ||
    /[\s@/?#\\]/.test(host.trim())
  )
    throw Error("请填写代理主机和端口，不含协议、路径或账号");
  return {
    name: name.trim(),
    address: protocol + "://" + host.trim(),
    auth,
    username: username.trim(),
    fingerprint,
    localDns,
    secret: secret || (clearSecret ? "" : null),
    headers: replaceHeaders || headers ? headers : null,
    privateKey: auth === "key" && privateKey ? privateKey : null,
  };
}
