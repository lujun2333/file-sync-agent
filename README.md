# file-sync-agent

一个基于 Java 8 的跨接口机文件同步程序。

它会持续监听本机源目录；当有新文件或文件更新时，等待文件稳定后，通过 `rsync over ssh` 同步到一台或多台远端接口机。源目录删除文件时，远端不会删除。

## 功能

- 递归监听源目录
- 启动时可扫描已有文件
- 新增和修改文件自动同步到多台远端机器
- 文件稳定后再传输，避免大文件写到一半就发送
- 使用 `rsync`，默认按大小和修改时间做增量判断
- 源文件删除时不删除远端文件
- 支持 `SSH 私钥` 或 `密码 + sshpass`

## 环境要求

- Linux
- JDK 8
- Maven 3.6+
- `rsync`
- `ssh`
- 如果使用密码认证，还需要 `sshpass`

检查命令：

```bash
java -version
javac -version
mvn -version
rsync --version
ssh -V
sshpass -V
```

## 构建

```bash
mvn clean package
```

产物：

```bash
target/file-sync-agent-1.0-SNAPSHOT.jar
```

## 配置

先复制示例配置：

```bash
cp sync-agent.properties.example sync-agent.properties
```

示例配置：

```properties
source.dir=/data/source
targets=node1,node2
stability.window.ms=5000
copy.threads=4
initial.sync=true
rsync.bin=rsync
sshpass.bin=sshpass

target.node1.host=10.10.1.11
target.node1.port=22
target.node1.user=bigdata
target.node1.auth.type=key
target.node1.key.path=/home/bigdata/.ssh/id_rsa
target.node1.remote.dir=/data/target
target.node1.remote.rsync.path=rsync
target.node1.strict.host.key.checking=false
target.node1.connect.timeout.seconds=10

target.node2.host=10.10.1.12
target.node2.port=22
target.node2.user=bigdata
target.node2.auth.type=password
target.node2.password=replace-with-real-password
target.node2.remote.dir=/data/target
target.node2.remote.rsync.path=rsync
target.node2.strict.host.key.checking=false
target.node2.connect.timeout.seconds=10
```

### 配置项说明

- `source.dir`
  本机源目录。

- `targets`
  目标机器标识列表，用英文逗号分隔。每个名字都要有对应的 `target.<name>.*` 配置。

- `stability.window.ms`
  文件稳定时间窗口。大文件建议设大一些，例如 `5000` 到 `30000`。

- `copy.threads`
  并发同步线程数。

- `initial.sync`
  启动后先扫描一次已有文件。

- `rsync.bin`
  本机 `rsync` 命令路径。

- `sshpass.bin`
  本机 `sshpass` 命令路径。只有密码认证时才需要。

- `target.<name>.host`
  目标机器 IP 或主机名。

- `target.<name>.port`
  SSH 端口。

- `target.<name>.user`
  SSH 用户名。

- `target.<name>.auth.type`
  `key` 或 `password`。

- `target.<name>.key.path`
  私钥路径。`auth.type=key` 时必填。

- `target.<name>.password`
  登录密码。`auth.type=password` 时必填。

- `target.<name>.remote.dir`
  远端根目录。源目录下的相对路径会拼接到这里。

- `target.<name>.remote.rsync.path`
  远端机器上的 `rsync` 命令路径，默认 `rsync`。

- `target.<name>.strict.host.key.checking`
  是否严格校验主机指纹。默认 `false`。

- `target.<name>.connect.timeout.seconds`
  SSH 连接超时时间。

## 使用方式

默认读取当前目录下的 `sync-agent.properties`：

```bash
java -jar target/file-sync-agent-1.0-SNAPSHOT.jar
```

指定配置文件：

```bash
java -jar target/file-sync-agent-1.0-SNAPSHOT.jar /opt/file-sync-agent/sync-agent.properties
```

## 同步行为

1. 监听 `source.dir` 及其子目录。
2. 文件创建或修改后，不会立刻传输，而是等待稳定窗口结束。
3. 确认文件在稳定窗口内没有继续变化后，再调用 `rsync`。
4. 远端不存在对应目录时，会先执行 `mkdir -p`。
5. 远端已存在相同文件时，`rsync` 会自动跳过。
6. 源文件删除时，远端不删除。

## 认证说明

### 方式一：SSH 私钥

推荐。更稳定，也更适合长期运行。

先验证：

```bash
ssh -i /home/bigdata/.ssh/id_rsa bigdata@10.10.1.11
rsync -e "ssh -i /home/bigdata/.ssh/id_rsa" /tmp/test.txt bigdata@10.10.1.11:/data/target/test.txt
```

### 方式二：密码 + sshpass

适合不能配私钥的环境，但安全性较差。

先安装：

```bash
sudo yum install -y sshpass
```

或：

```bash
sudo apt-get install -y sshpass
```

验证：

```bash
sshpass -p 'your-password' ssh bigdata@10.10.1.12
```

## 后台运行

```bash
nohup java -jar target/file-sync-agent-1.0-SNAPSHOT.jar /opt/file-sync-agent/sync-agent.properties > logs.out 2>&1 &
```

## systemd 示例

`/etc/systemd/system/file-sync-agent.service`

```ini
[Unit]
Description=File Sync Agent
After=network.target

[Service]
Type=simple
User=bigdata
WorkingDirectory=/opt/file-sync-agent
ExecStart=/usr/bin/java -jar /opt/file-sync-agent/file-sync-agent-1.0-SNAPSHOT.jar /opt/file-sync-agent/sync-agent.properties
Restart=always
RestartSec=5

[Install]
WantedBy=multi-user.target
```

## 注意事项

- 这是“源端主动推送”模型，程序需要运行在能访问源目录的机器上。
- 当前不做删除同步。
- 当前没有断点续传状态管理，依赖 `rsync` 自身能力。
- 如果远端目录权限不够，`mkdir -p` 或 `rsync` 会失败。
- 密码认证依赖本机安装 `sshpass`。
- 如果远端未安装 `rsync`，需要安装，或者调整 `target.<name>.remote.rsync.path`。

## 建议

- 认证方式优先用 `SSH key`
- `stability.window.ms=10000`
- `copy.threads=2` 或 `4`
- 先手工验证一条 `rsync` 命令，再上服务
