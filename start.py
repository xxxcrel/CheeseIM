#!/usr/bin/env python3
"""CheeseIM 前台联调入口。按模式构建服务，等待就绪后启动客户端。"""
import argparse
import os
import re
import shutil
import signal
import socket
import subprocess as sp
import sys
import time
from http.client import HTTPException
from pathlib import Path
from urllib.request import ProxyHandler, build_opener

ROOT = Path(__file__).resolve().parent
SERVER = ROOT / "server"
APPS = ROOT / "apps"
LOGS = ROOT / "logs/launcher"
MODES = ("standalone", "standard", "cluster")
SERVICES = {"postbook": 19085, "postdepot": 19086, "postmaster": 19081,
            "postman": 19082, "postoffice": 19080, "postdesk": 19079}
CLIENTS = {"web": "CheeseWeb", "box": "CheeseBox", "desk": "CheeseDesk"}
HTTP = build_opener(ProxyHandler({}))


def select(prompt, choices, multi=False):
    cmd = ["fzf", "--height=12", "--reverse", "--border", "--no-sort", "--prompt", prompt]
    if multi:
        cmd += ["--multi", "--header", "Tab 多选 · Enter 确认 · Esc 取消"]
    result = sp.run(cmd, input="\n".join(choices), text=True, stdout=sp.PIPE)
    if result.returncode:
        raise SystemExit(0 if result.returncode in (1, 130) else result.returncode)
    return result.stdout.splitlines()


def arguments():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("mode", nargs="?", choices=MODES)
    for key, name in CLIENTS.items():
        parser.add_argument("--" + key, action="store_true", help="启动 " + name)
    parser.add_argument("--no-ops", action="store_true", help="跳过 ops-center")
    parser.add_argument("--skip-build", action="store_true", help="复用已构建的服务端 JAR")
    parser.add_argument("--aot", action="store_true", help="启用 JDK 25 AOT Cache（自动解压并训练 app.aot）")
    parser.add_argument("--dry-run", action="store_true", help="仅显示启动计划")
    parser.add_argument("--env-file", type=Path, help="配置文件，每行 KEY=VALUE")
    args = parser.parse_args()
    if not args.mode:
        args.mode = "standalone"
        if sys.stdin.isatty() and shutil.which("fzf") and not args.dry_run:
            args.mode = select("运行模式 › ", MODES)[0]
            if not any(getattr(args, key) for key in CLIENTS):
                chosen = select("附加客户端 › ", ["仅服务端", *CLIENTS.values()], True)
                for key, name in CLIENTS.items():
                    setattr(args, key, name in chosen)
    return args


def settings(args):
    filename = "cluster.env" if args.mode == "cluster" else "local.env"
    path = args.env_file or Path.home() / ".config/cheeseim" / filename
    env = os.environ.copy()
    if args.env_file or path.exists():
        for n, line in enumerate(path.read_text().splitlines(), 1):
            if not line.strip() or line.lstrip().startswith("#"):
                continue
            key, sep, value = line.partition("=")
            if not sep or not re.fullmatch(r"[A-Za-z_]\w*", key):
                raise ValueError(f"{path} 第 {n} 行应为 KEY=VALUE")
            env.setdefault(key, value)
    if env.get("CHEESEIM_RUNTIME_MODE", args.mode) != args.mode:
        raise ValueError("CHEESEIM_RUNTIME_MODE 与启动模式冲突，旧拆分配置 standalone 请改为 standard")
    if args.mode != "cluster":
        env.setdefault("CHEESEIM_POSTGRES_URL", "jdbc:postgresql://127.0.0.1:5432/cheese_im")
        env.setdefault("CHEESEIM_POSTGRES_USERNAME", "cheeseim")
        env.setdefault("SPRING_DATA_REDIS_PASSWORD", env.get("REDIS_PASSWORD", ""))
        env.setdefault("CHEESEIM_POSTOFFICE_DIRECT_PUSH_HOST", "127.0.0.1")
        env.setdefault("CHEESEIM_POSTOFFICE_DIRECT_PUSH_ADVERTISE_HOST", "127.0.0.1")
    if args.mode == "standard":
        env.setdefault("CONSUL_SERVER_ADDR", "127.0.0.1:8500")
        env.setdefault("KAFKA_BOOTSTRAP_SERVERS", env.get("SPRING_KAFKA_BOOTSTRAP_SERVERS", "127.0.0.1:9092"))
        # 与 standalone 共用本地开发密钥，集群不继承。
        for key, value in re.findall(r'\$\{(CHEESEIM_\w+_SECRET):([^}]+)\}',
                                     (SERVER / "infra/config/src/main/resources/application-posthub.yml").read_text()):
            env.setdefault(key, value)
        if env.get("CHEESEIM_QUEUE_TYPE", "kafka") == "kafka":
            env["SPRING_KAFKA_BOOTSTRAP_SERVERS"] = env["KAFKA_BOOTSTRAP_SERVERS"]
    return env


def cluster_profile(env):
    required = ["CHEESEIM_POSTGRES_URL", "CHEESEIM_POSTGRES_USERNAME", "CHEESEIM_POSTGRES_PASSWORD",
                "KAFKA_BOOTSTRAP_SERVERS", "CONSUL_SERVER_ADDR", "CHEESEIM_TOKEN_SECRET",
                "CHEESEIM_SERVER_API_SECRET", "CHEESEIM_MEDIA_ATTACHMENT_TOKEN_SECRET",
                "CHEESEIM_DIRECT_PUSH_AUTH_TOKEN", "CHEESEIM_POSTOFFICE_NODE_ID"]
    sentinel = bool(env.get("REDIS_SENTINEL_NODES"))
    if sentinel and env.get("REDIS_CLUSTER_NODES"):
        raise ValueError("Redis Sentinel 和 Cluster 只能选择一种")
    required += ["REDIS_SENTINEL_NODES", "REDIS_SENTINEL_MASTER"] if sentinel else ["REDIS_CLUSTER_NODES"]
    missing = [key for key in required if not env.get(key)]
    if missing:
        raise ValueError("cluster 缺少配置 " + ", ".join(missing))
    return "cluster," + ("redis-sentinel" if sentinel else "redis-cluster")


def java25():
    homes = [Path(os.environ[k]) for k in ("JAVA25_HOME", "JAVA_HOME") if os.getenv(k)]
    for root in (Path.home() / ".jdks", Path(os.getenv("GRADLE_USER_HOME", Path.home() / ".gradle")) / "jdks"):
        if root.exists():
            homes.extend(file.parent for file in root.glob("**/release"))
    for java in [*(h / "bin/java" for h in homes), shutil.which("java")]:
        if java and Path(java).is_file():
            result = sp.run([java, "-version"], capture_output=True, text=True)
            if re.search(r'version "25[."]', result.stderr):
                return java
    raise RuntimeError("未找到 JDK 25，请设置 JAVA25_HOME")


def build(args, modules):
    (ROOT / "build").mkdir(exist_ok=True)
    if not args.skip_build:
        sp.run(["./gradlew", "--no-configuration-cache", *(f":{m}:bootJar" for m in modules)],
               cwd=SERVER, check=True)
    if args.web or args.desk:
        sdk = ROOT / "sdks/ts"
        if not (sdk / "node_modules/.bin/tsc").exists():
            sp.run(["npm", "ci"], cwd=sdk, check=True)
        sp.run(["npm", "run", "build"], cwd=sdk, check=True)
        if not (APPS / "node_modules/@cheeseim/sdk").exists() or not (APPS / "node_modules/.bin/vite").exists():
            sp.run(["npm", "install", "--no-save"], cwd=APPS, check=True)
    if args.desk:
        sp.run(["npm", "run", "build"], cwd=APPS / "CheeseDesk/frontend", check=True)
    for client in ("box", "desk"):
        if getattr(args, client):
            name = CLIENTS[client]
            target = ["./cmd/cheesebox"] if client == "box" else ["-tags", "production,private_mac_apis", "."]
            sp.run(["go", "build", "-o", ROOT / "build" / name, *target], cwd=APPS / name, check=True)


def prepare_aot(java, module):
    folder = "services" if module in SERVICES else "runtime"
    jars = [p for p in (SERVER / folder / module / "build/libs").glob(f"{module}-*.jar")
            if not p.name.endswith(("-plain.jar", "-sources.jar", "-javadoc.jar"))]
    if not jars:
        raise RuntimeError(f"{module} 缺少 bootJar，请去掉 --skip-build")
    latest_jar = max(jars, key=lambda p: p.stat().st_mtime)
    aot_dir = SERVER / "build/aot" / module
    aot_file = aot_dir / "app.aot"
    app_jar = aot_dir / "app.jar"
    if not aot_file.exists() or not app_jar.exists() or aot_file.stat().st_mtime < latest_jar.stat().st_mtime:
        script = SERVER / "scripts/aot-cache.sh"
        env = os.environ.copy()
        env["JAVA_BIN"] = str(java)
        sp.run(["bash", str(script), module, str(aot_dir)], cwd=ROOT, env=env, check=True)
    return app_jar, aot_file


def service_command(java, module, mode, env, profile, use_aot=False):
    folder = "services" if module in SERVICES else "runtime"
    jars = [p for p in (SERVER / folder / module / "build/libs").glob(f"{module}-*.jar")
            if not p.name.endswith(("-plain.jar", "-sources.jar", "-javadoc.jar"))]
    if not jars:
        raise RuntimeError(f"{module} 缺少 bootJar，请去掉 --skip-build")
    # 复用 Gradle 的 Chronicle 模块开放列表。
    flags = re.search(r"chronicleJvmArgs\s*=\s*\[([^\]]+)\]", (SERVER / "build.gradle").read_text())
    if not flags:
        raise RuntimeError("未找到 server/build.gradle 中的 chronicleJvmArgs")
    jvm_args = re.findall(r"'([^']+)'", flags[1])
    if use_aot and module != "ops-center":
        app_jar, aot_file = prepare_aot(java, module)
        cmd = [java, "-XX:+UseCompactObjectHeaders", f"-XX:AOTCache={aot_file}", *jvm_args, "-jar", app_jar]
    else:
        cmd = [java, *jvm_args, "-jar", max(jars, key=lambda p: p.stat().st_mtime)]
    if module != "postoffice" and module != "posthub":
        env.pop("CHEESEIM_POSTOFFICE_NODE_ID", None)
    if module == "ops-center":
        env.pop("CHEESEIM_QUEUE_TYPE", None)
        if mode != "standalone":
            env.setdefault("CHEESEIM_OPS_CONSUL_ENABLED", "true")
            env.setdefault("CHEESEIM_OPS_CONSUL_URL", "http://" + env["CONSUL_SERVER_ADDR"])
        return cmd
    cmd.append("--cheeseim.runtime.mode=" + mode)
    if mode == "cluster":
        cmd.append("--spring.profiles.active=" + profile)
    elif mode == "standard":
        env.setdefault("CHEESEIM_QUEUE_TYPE", "kafka")
    else:
        cmd.append("--cheeseim.queue.type=chronicle")
    return cmd


def verify(processes):
    for name, proc in processes.items():
        if proc.poll() is not None:
            raise RuntimeError(f"{name} 已退出 ({proc.returncode})，查看 {LOGS}/{name}.log")


def wait_ready(processes, urls):
    deadline = time.monotonic() + 120
    while urls:
        verify(processes)
        for name, url in list(urls.items()):
            try:
                with HTTP.open(url, timeout=1) as response:
                    if response.status == 200:
                        print(f"✓ {name} 就绪", flush=True)
                        del urls[name]
            except (OSError, HTTPException):
                pass
        if urls and time.monotonic() > deadline:
            raise RuntimeError(f"{', '.join(urls)} 就绪超时，请查看 {LOGS}")
        if urls:
            time.sleep(0.5)


def run(args):
    modules = {"posthub": 19079} if args.mode == "standalone" else dict(SERVICES)
    if not args.no_ops:
        modules["ops-center"] = 19090
    clients = [name for key, name in CLIENTS.items() if getattr(args, key)]
    print(f"{args.mode} · " + " + ".join([*modules, *clients]), flush=True)
    if args.dry_run:
        return
    env = settings(args)
    if args.box and not sys.stdin.isatty():
        raise RuntimeError("CheeseBox 需要交互终端")
    profile = cluster_profile(env) if args.mode == "cluster" else None
    if args.mode == "standard":
        dependencies = {"Consul": env["CONSUL_SERVER_ADDR"]}
        if env.get("CHEESEIM_QUEUE_TYPE", "kafka") == "kafka":
            dependencies["Kafka"] = env["KAFKA_BOOTSTRAP_SERVERS"]
        missing = []
        for name, addresses in dependencies.items():
            for addr in addresses.split(","):
                host, port = addr.strip().rsplit(":", 1)
                try:
                    socket.create_connection((host.strip("[]"), int(port)), timeout=2).close()
                    break
                except OSError:
                    continue
            else:
                missing.append(name)
        if missing:
            raise RuntimeError(f"{', '.join(missing)} 未就绪，请先启动依赖或选择 standalone")
    urls = {}
    if args.web:
        web_port = int(os.getenv("CHEESEWEB_PORT", "5173"))
        with socket.socket() as sock:
            if sock.connect_ex(("127.0.0.1", web_port)) == 0:
                raise RuntimeError(f"CheeseWeb 端口 {web_port} 已占用")
    for name, default in modules.items():
        key = "OPS" if name == "ops-center" else name.upper()
        port = default if name == "posthub" else int(env.get(f"CHEESEIM_{key}_MANAGEMENT_PORT", default))
        with socket.socket() as sock:
            if sock.connect_ex(("127.0.0.1", port)) == 0:
                raise RuntimeError(f"{name} 管理端口 {port} 已占用")
        urls[name] = f"http://127.0.0.1:{port}/actuator/health/readiness"

    build(args, modules)
    java = java25()
    LOGS.mkdir(parents=True, exist_ok=True)
    print(f"日志目录 {LOGS} · Ctrl-C 停止本次启动", flush=True)
    processes = {}

    def launch(name, cmd, cwd, config):
        with (LOGS / f"{name}.log").open("w") as log:
            processes[name] = sp.Popen(cmd, cwd=cwd, env=config, stdin=sp.DEVNULL, stdout=log,
                                       stderr=sp.STDOUT, start_new_session=True)
        print(f"启动 {name} · PID {processes[name].pid}", flush=True)

    try:
        for name in modules:
            config = env.copy()
            if name != "posthub":
                for secret, allowed in (("CHEESEIM_SERVER_API_SECRET", ("postdesk",)),
                                        ("CHEESEIM_TOKEN_SECRET", ("postdesk", "postoffice")),
                                        ("CHEESEIM_MEDIA_ATTACHMENT_TOKEN_SECRET", ("postdepot", "postoffice"))):
                    if name not in allowed:
                        config.pop(secret, None)
            launch(name, service_command(java, name, args.mode, config, profile, use_aot=args.aot), SERVER, config)
        wait_ready(processes, urls)
        print(f"HTTP 端口 {env.get('CHEESEIM_POSTDESK_PORT', 18079) if args.mode != 'standalone' else 18079}"
              " · WebSocket 5147 · TCP 5148", flush=True)
        if not args.no_ops:
            print(f"ops-center 端口 {env.get('CHEESEIM_OPS_PORT', 18090)}", flush=True)
        if args.web:
            web = os.environ.copy()
            web.setdefault("CHEESEWEB_HOST", "127.0.0.1")
            launch("CheeseWeb", ["npm", "run", "dev"], APPS / "CheeseWeb", web)
            url = f"http://127.0.0.1:{web_port}"
            wait_ready(processes, {"CheeseWeb": url})
            print(url, flush=True)
        if args.desk:
            launch("CheeseDesk", [ROOT / "build/CheeseDesk"], APPS / "CheeseDesk", os.environ)
        if args.box:
            sp.run([ROOT / "build/CheeseBox"], cwd=APPS / "CheeseBox", check=True)
        else:
            while True:
                verify(processes)
                time.sleep(1)
    finally:
        signal.signal(signal.SIGINT, signal.SIG_IGN)
        print("停止本次启动的服务…", flush=True)
        for proc in reversed(list(processes.values())):
            if proc.poll() is None:
                try:
                    os.killpg(proc.pid, signal.SIGTERM)
                except ProcessLookupError:
                    pass
        deadline = time.monotonic() + 40
        for name, proc in processes.items():
            try:
                proc.wait(timeout=max(0, deadline - time.monotonic()))
            except sp.TimeoutExpired:
                print(f"{name} 退出超时，结束本次进程组", file=sys.stderr)
                os.killpg(proc.pid, signal.SIGKILL)
                proc.wait()


if __name__ == "__main__":
    try:
        signal.signal(signal.SIGTERM, signal.default_int_handler)
        signal.signal(signal.SIGHUP, signal.default_int_handler)
        run(arguments())
    except KeyboardInterrupt:
        pass
    except (OSError, RuntimeError, ValueError, sp.CalledProcessError) as error:
        sys.exit(str(error))
