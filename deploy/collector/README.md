# 现场采集程序（Modbus / OPC UA）

装在现场，定时读取只会 Modbus 的电表、PLC，以及 PLC、SCADA 上的 OPC UA 服务器，作为网关把数据报给平台。读哪些测点、设备在哪个地址都在平台上配置，改配置不用来现场。

## 安装

1. 在平台上建一个网关产品和一台网关设备，把要采集的设备绑定为它的子设备。
2. 准备一台能同时访问现场设备和平台的机器（Windows 或 Linux，256 MB 内存足够），解压安装包。包里没有 `runtime/` 目录时，机器上要有 Java 21。
3. 平台上打开网关详情 →「采集」→「安装说明」，把内容存成程序目录里的 `collector.properties`，补上网关的密钥。
4. 运行 `start.bat`（Windows）或 `start.sh`（Linux）。平台上显示「采集程序在线」就好了。

开机自启：Linux 用包里的 `conduit-collector.service`；Windows 在「任务计划程序」里建一个「计算机启动时」运行 `start.bat` 的任务。

用 Docker 时：镜像由 `deploy/standalone/docker/java.Dockerfile` 构建（`MODULE=conduit-collector`、`JAR_NAME=conduit-collector-exec`），配置用同名环境变量，数据目录 `COLLECTOR_DATA_DIR` 要挂到卷上，否则重建容器会丢掉没发出去的数据。

## 在平台上配置

- **点表**：产品详情 →「采集点表」，先选采集方式。Modbus 的地址从 0 开始，旁边显示说明书常用的写法（保持寄存器 0 即 40001）。
- **设备地址**：网关详情 →「采集」，逐台设置，或导出 CSV 填好后导入。
- **试读**：设好地址后点「试读」。Modbus 并排显示原始字节、原始值与换算后的值。数值离谱时多半是字节顺序不对，差一个测点时多半是地址差 1。

保存后约 1 分钟内生效。

## 串口设备

经串口服务器接入：串口服务器设成透传（TCP Server）模式，平台上报文格式选「RTU over TCP」，地址填串口服务器的 IP 与端口，站号填设备自己的。串口服务器自带 Modbus 网关功能时选「Modbus TCP」。

## OPC UA

在网关的「采集」里添加连接，在点表里「浏览选点」。完整步骤见平台「接入中心」的设备接入说明 10.12 节。现场要做的有两件：

- **信任证书**：缺省加密，双方要互相信任。第一次用到 OPC UA 时，采集程序在 `data/opcua` 生成自己的证书；把 `collector.der` 导入 PLC 的信任列表，或在 PLC 的「被拒绝的证书」里选信任。服务器的证书在平台页面上确认。
- **登录账号**：用密码登录时，账号写在 `collector.properties` 里，平台上只填名称。建议给采集程序单独建一个只读账号。

  ```properties
  COLLECTOR_OPCUA_PLC1_USERNAME=reader
  COLLECTOR_OPCUA_PLC1_PASSWORD=
  ```

  对应页面上的账号名称 `plc1`（不分大小写），可以写多个。改完重启采集程序。

重装或换机器时把 `data` 目录一起搬过去，否则证书会换，每台 PLC 都要重新信任。`data/opcua/identity.p12` 含私钥，不要发给别人。

## 断网与断电

- 平台连不上时照常采集，数据存在 `data/queue`，最多 7 天或 1 GB，超出后丢最早的；恢复后按时间先后补传，平台确认收到才删。
- 断电最多丢约 1 秒的数据。重启后先用上次保存的配置继续采集，不必等平台。
- 某台设备连续 3 次读不到才报离线，之后每 30 秒试一次，恢复后自动继续。读不到时没有数据，不会报 0。

## 限制

- 只读，不写寄存器、不写 OPC UA 的值，不能远程控制。
- 一个网关只能运行一个采集程序，最多 200 台设备；更多时多建几个网关。
- 同一个 IP 和端口上的设备依次读取，设备多、间隔短时读不过来会自动拉长间隔。
- 用模拟的 Modbus 设备与 OPC UA 服务器验收过，还没有在真实电表或 PLC 上测过，不能保证兼容某个具体型号。
- OPC UA 部分使用开源库 [Eclipse Milo](https://github.com/eclipse-milo/milo)（EPL 2.0）。

## 日志

`logs/conduit-collector.log`，每天一个，保留 14 天。不记密钥与上报内容。

## 打包

在仓库里执行 `deploy/collector/package.sh [JRE 目录]`，生成 `target/conduit-collector-<短提交>.zip`。
