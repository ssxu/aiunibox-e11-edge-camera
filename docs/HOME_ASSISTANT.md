# Home Assistant 场景建议

## 推荐仪表盘

在同一张网格卡中放置：

1. `camera.*摄像头` 实时画面
2. `button.*画面向左`、`button.*画面向右`
3. `button.*回到常用位置`
4. `light.*补光灯`
5. `select.*夜视场景`
6. `switch.*隐私模式`
7. `switch.*屏幕电源`
8. `binary_sensor.*屏幕点亮`
9. `binary_sensor.*正在观看`
10. `switch.*移动侦测` 与 `binary_sensor.*检测到人体`
11. `binary_sensor.*移动侦测触发`
12. `select.*移动侦测灵敏度`
13. `number.*短片保留天数`
14. `sensor.*短片数量`、`sensor.*短片占用`、`sensor.*最近事件`

开启移动侦测后，人体检测、事件短片和 Bark 推送都在设备端完成；HA 只读取状态和
控制开关，不做视频分析。`switch.*视频采集` 用于暂停采集，与隐私模式的区别是
隐私模式还会停止移动侦测和事件记录。

首次使用时，把镜头转到日常方向，依次按“当前位置设为零点”和“保存当前位置”。

## 在家自动隐私

下面是自动化逻辑示例。实体 ID 以 Home Assistant 实际生成结果为准：

```yaml
alias: 中屏摄像头在家隐私
triggers:
  - trigger: state
    entity_id: person.example
actions:
  - choose:
      - conditions: "{{ trigger.to_state.state == 'home' }}"
        sequence:
          - action: switch.turn_on
            target:
              entity_id: switch.e11_privacy
    default:
      - action: switch.turn_off
        target:
          entity_id: switch.e11_privacy
mode: restart
```

## 夜间定时熄屏

设备自带屏幕，`switch.*屏幕电源` 可以打开或熄灭它，`binary_sensor.*屏幕点亮`
反映当前真实亮灭状态。熄屏只影响设备自身显示，摄像头采集、RTSP/WebRTC 推流和
HTTP 控制不受影响，因此夜间熄屏不会中断监控。

设备端控制页「屏幕节能」已内置白天/夜晚无操作熄屏等待、夜间固定熄屏时段和白天
人感亮屏，通常不需要再用 HA 定时任务控制屏幕。HA 的屏幕开关仍可用于手动覆盖或
临时点亮/熄灭；如果同时使用定时任务，请避免与设备端策略互相抢屏幕。

下面示例在 23:00 熄屏、次日 07:00 点亮，实体 ID 以 Home Assistant 实际生成结果为准：

```yaml
alias: 夜间定时熄灭中屏屏幕
triggers:
  - trigger: time
    at: "23:00:00"
  - trigger: time
    at: "07:00:00"
actions:
  - choose:
      - conditions: "{{ now().hour >= 7 and now().hour < 23 }}"
        sequence:
          - action: switch.turn_on
            target:
              entity_id: switch.e11_screen
    default:
      - action: switch.turn_off
        target:
          entity_id: switch.e11_screen
mode: single
```

熄屏需要设备 root：应用通过 `su -c input keyevent` 发送电源键。如果 Magisk 未授权，
开关会失败并在实体状态中反映真实屏幕状态。

## 扫地机异常观察

先把摄像头对准扫地机充电座并保存“常用位置”，再创建自动化：

```yaml
alias: 扫地机异常时查看充电座
triggers:
  - trigger: state
    entity_id: vacuum.example
    to: error
actions:
  - action: button.press
    target:
      entity_id: button.e11_go_home
  - delay: "00:00:03"
  - action: camera.snapshot
    target:
      entity_id: camera.e11_camera
    data:
      filename: /config/www/e11-vacuum-error.jpg
mode: single
```

## 观看提示

设备侧全部可控指示灯默认关闭，MediaMTX 检测到读取者时也不会自动亮灯。
“正在观看”二元传感器仅报告观看状态；如果自行在 Home Assistant 中添加通知或灯光
自动化，这些动作由该自动化控制。希望保持全关灯时，不要配置观看联动灯光。

## 已知边界

- 云台只有水平旋转，没有俯仰。
- 云台位置是软件累计值，外部直接执行厂商命令会造成漂移。
- API Token 不覆盖 MediaMTX 视频端口，需要单独配置视频鉴权或网络隔离。
- 隐私模式会关闭 Camera2 与 RTSP 发布，但 HTTP 控制服务仍保持在线。
