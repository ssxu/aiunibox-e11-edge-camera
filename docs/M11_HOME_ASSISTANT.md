# M11 Home Assistant 接入

面向 **AIUniBOX-M11**：只把设备作为摄像头接入 Home Assistant，使用 M11 专用插件
`custom_components/aiunibox_m11`。该插件与 E11 插件（`custom_components/aiunibox_e11`）
是**两个独立集成**（domain 分别为 `aiunibox_m11` / `aiunibox_e11`），可同时安装、互不影响。
不启用端侧姿态/哭声识别，因此没有 NPU/AI 相关步骤。

## 设备侧准备

确认应用与 MediaMTX 守护在运行（M11 无 Magisk，**没有开机自启**，重启后需手动执行
`deploy/m11/README.md` 第 3 步的守护命令）：

```bash
curl http://<设备IP>:8080/api/info      # 返回 capabilities，M11 上 motor/led/vendorTool/npu 均为 false
ffprobe -rtsp_transport tcp "rtsp://admin:admin@<设备IP>:8554/cam"   # 触发按需采集并出流
```

- API 端口 `8080`，RTSP 端口 `8554`。
- 管理接口与 RTSP/HLS/WebRTC 均启用 HTTP Basic 认证，用户名/密码在设备网页修改
  （默认 `admin` / `admin`，首次登录后请立即修改）。
- 视频为按需流：HA 开始播放时才采集，无人观看自动待机。

## 安装集成

1. 把仓库 `custom_components/aiunibox_m11/` 复制到 HA 的 `/config/custom_components/`，
   重启 Home Assistant。
2. 设置 → 设备与服务 → 添加集成 → 搜索「AIUniBOX-M11 Edge Camera」。
3. 填写：
   - 设备 IP 或主机名：`<设备IP>`
   - HTTP API 端口：`8080`
   - RTSP 端口：`8554`
   - 用户名 / 密码：设备管理页的登录凭据（默认 `admin` / `admin`）
   - 设备名称：自定（如「M11 看护」）
4. 提交后建立 1 个设备与若干实体。

组件按 `/api/info` 的 `capabilities` 决定是否注册实体；旧固件没有该字段时行为不变。

## M11 上的实体

| 实体 | M11 | 说明 |
| --- | --- | --- |
| 摄像头 | 可用 | RTSP 实时画面 + `/snapshot` 快照 |
| 视频流（binary_sensor） | 可用 | 采集/编码/推流是否健康 |
| 正在观看（binary_sensor） | 可用 | MediaMTX 是否有读取者 |
| 隐私模式（switch） | 可用 | 开启后停采集与 RTSP 发布，控制服务仍在线 |
| 运行时间（sensor） | 可用 | 应用服务运行时长 |
| 云台按钮 ×5 | 隐藏 | `motor=false` |
| 补光 / 状态灯 | 隐藏 | `led=false` |
| 夜视场景（select） | 隐藏 | `vendorTool=false` |
| IR-CUT（switch） | 隐藏 | `vendorTool=false` |
| 云台软件角度（sensor） | 隐藏 | `motor=false` |

设备信息中的名称/型号取自 `/api/info`，M11 会显示为 M11，不会误显示成 E11。

## 验证

1. 实体列表只出现上表「可用」项。
2. 打开摄像头卡片能出画面（首次触发按需唤醒，稍等数秒）。
3. `camera.snapshot` 能保存图片。
4. 停止播放后，`视频流` / `正在观看` 回到关闭，设备进入待机。
5. 如需通知类自动化：调用可复用脚本 `script.send_to_all_mobile_devices`（推送到全部 Bark
   手机），并用 `sensor.wo_de_iphone_last_push_status` 与 `sensor.wo_de_iphone_last_push_time`
   确认真实送达，而不是只看自动化执行成功。

## 自动化示例

在家自动隐私（实体 ID 以 HA 实际生成为准）：

```yaml
alias: M11 在家隐私
triggers:
  - trigger: state
    entity_id: person.example
actions:
  - choose:
      - conditions: "{{ trigger.to_state.state == 'home' }}"
        sequence:
          - action: switch.turn_on
            target:
              entity_id: switch.<m11>_隐私模式
    default:
      - action: switch.turn_off
        target:
          entity_id: switch.<m11>_隐私模式
mode: restart
```

异常时抓拍：

```yaml
alias: M11 异常抓拍
triggers:
  - trigger: state
    entity_id: binary_sensor.<m11>_正在观看
    to: "on"
actions:
  - delay: "00:00:03"
  - action: camera.snapshot
    target:
      entity_id: camera.<m11>_摄像头
    data:
      filename: /config/www/m11-snapshot.jpg
mode: single
```

## 边界

- **无开机自启**：设备重启后守护不会自动拉起，HA 会显示离线。需要长期在线时，要么刷入
  Magisk 用 `service.d`，要么用 HA 自动化在离线时提醒手动启动。
- RTSP 依赖 HA 主机与设备网络可达（同网段或放行 `8554`）。
- 隐私模式下视频不可用，仅保留设备控制与状态。
- 设备重启后若 `/api/info` 的 `capabilities` 变化（例如刷机后出现硬件），可在集成
  「重新配置」或重启 HA 后获得对应实体。
