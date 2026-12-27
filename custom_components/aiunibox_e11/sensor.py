"""Diagnostic sensors for AIUniBOX-E11."""

from __future__ import annotations

from datetime import datetime, timezone
from typing import Any

from homeassistant.components.sensor import (
    SensorDeviceClass,
    SensorEntity,
    SensorStateClass,
)
from homeassistant.config_entries import ConfigEntry
from homeassistant.const import (
    DEGREE,
    UnitOfInformation,
    UnitOfTime,
)
from homeassistant.core import HomeAssistant
from homeassistant.helpers.entity import EntityCategory
from homeassistant.helpers.entity_platform import AddConfigEntryEntitiesCallback

from . import E11RuntimeData
from .entity import E11Entity


async def async_setup_entry(
    hass: HomeAssistant,
    entry: ConfigEntry,
    async_add_entities: AddConfigEntryEntitiesCallback,
) -> None:
    """Set up position, storage and detection sensors."""
    runtime = entry.runtime_data
    async_add_entities(
        [
            E11PanPosition(runtime),
            E11Uptime(runtime),
            E11PersonCount(runtime),
            E11NpuInference(runtime),
            E11ClipCount(runtime),
            E11ClipBytes(runtime),
            E11FreeStorage(runtime),
            E11LastEvent(runtime),
            E11VisionClasses(runtime),
        ]
    )


class E11PanPosition(E11Entity, SensorEntity):
    """Software-tracked pan angle."""

    _attr_name = "云台软件角度"
    _attr_icon = "mdi:rotate-360"
    _attr_native_unit_of_measurement = DEGREE

    def __init__(self, runtime: E11RuntimeData) -> None:
        super().__init__(runtime, "pan_position")

    @property
    def native_value(self) -> float:
        """Return position relative to the software zero."""
        return round(float((self.coordinator.data or {}).get("positionDegrees", 0)), 1)


class E11Uptime(E11Entity, SensorEntity):
    """App service uptime."""

    _attr_name = "运行时间"
    _attr_icon = "mdi:timer-outline"
    _attr_native_unit_of_measurement = UnitOfTime.SECONDS
    _attr_entity_category = EntityCategory.DIAGNOSTIC

    def __init__(self, runtime: E11RuntimeData) -> None:
        super().__init__(runtime, "uptime")

    @property
    def native_value(self) -> int:
        """Return service uptime in seconds."""
        return int((self.coordinator.data or {}).get("uptimeSeconds", 0))


class E11PersonCount(E11Entity, SensorEntity):
    """People detected in the latest NPU frame."""

    _attr_name = "检出人体数量"
    _attr_icon = "mdi:account-multiple"
    _attr_state_class = SensorStateClass.MEASUREMENT

    def __init__(self, runtime: E11RuntimeData) -> None:
        super().__init__(runtime, "person_count")

    @property
    def native_value(self) -> int:
        """Return the current person count."""
        return int((self.coordinator.data or {}).get("personCount", 0))


class E11NpuInference(E11Entity, SensorEntity):
    """Latest on-device NPU inference time."""

    _attr_name = "NPU 推理耗时"
    _attr_icon = "mdi:timer-sand"
    _attr_device_class = SensorDeviceClass.DURATION
    _attr_native_unit_of_measurement = UnitOfTime.MILLISECONDS
    _attr_entity_category = EntityCategory.DIAGNOSTIC

    def __init__(self, runtime: E11RuntimeData) -> None:
        super().__init__(runtime, "npu_inference")

    @property
    def native_value(self) -> int:
        """Return the last inference time in milliseconds."""
        return int((self.coordinator.data or {}).get("npuInferenceMs", 0))


class E11ClipCount(E11Entity, SensorEntity):
    """Number of stored event clips."""

    _attr_name = "短片数量"
    _attr_icon = "mdi:filmstrip"
    _attr_state_class = SensorStateClass.MEASUREMENT

    def __init__(self, runtime: E11RuntimeData) -> None:
        super().__init__(runtime, "clip_count")

    @property
    def native_value(self) -> int:
        """Return the stored clip count."""
        return int((self.coordinator.data or {}).get("clipCount", 0))


class E11ClipBytes(E11Entity, SensorEntity):
    """Total size of stored event clips."""

    _attr_name = "短片占用"
    _attr_icon = "mdi:database"
    _attr_device_class = SensorDeviceClass.DATA_SIZE
    _attr_native_unit_of_measurement = UnitOfInformation.BYTES

    def __init__(self, runtime: E11RuntimeData) -> None:
        super().__init__(runtime, "clip_bytes")

    @property
    def native_value(self) -> int:
        """Return total clip bytes."""
        return int((self.coordinator.data or {}).get("clipBytes", 0))


class E11FreeStorage(E11Entity, SensorEntity):
    """Free space on the device's app storage."""

    _attr_name = "可用存储"
    _attr_icon = "mdi:harddisk"
    _attr_device_class = SensorDeviceClass.DATA_SIZE
    _attr_native_unit_of_measurement = UnitOfInformation.BYTES
    _attr_entity_category = EntityCategory.DIAGNOSTIC

    def __init__(self, runtime: E11RuntimeData) -> None:
        super().__init__(runtime, "free_storage")

    @property
    def native_value(self) -> int:
        """Return free bytes."""
        return int((self.coordinator.data or {}).get("freeStorageBytes", 0))


class E11LastEvent(E11Entity, SensorEntity):
    """Timestamp of the most recent motion event."""

    _attr_name = "最近事件"
    _attr_icon = "mdi:calendar-clock"
    _attr_device_class = SensorDeviceClass.TIMESTAMP

    def __init__(self, runtime: E11RuntimeData) -> None:
        super().__init__(runtime, "last_event")

    @property
    def native_value(self) -> datetime | None:
        """Return the last event time as an aware datetime."""
        value = (self.coordinator.data or {}).get("lastEventAt")
        if not value:
            return None
        return datetime.fromtimestamp(int(value) / 1000, tz=timezone.utc)


class E11VisionClasses(E11Entity, SensorEntity):
    """Enabled vision classes with their display names as attributes."""

    _attr_name = "视觉检测类别"
    _attr_icon = "mdi:eye-check"
    _attr_entity_category = EntityCategory.DIAGNOSTIC

    def __init__(self, runtime: E11RuntimeData) -> None:
        super().__init__(runtime, "vision_classes", aux=True)

    @property
    def _vision(self) -> dict[str, Any]:
        """Return the cached vision payload."""
        return (self.coordinator.data or {}).get("vision") or {}

    @property
    def native_value(self) -> int:
        """Return how many classes are enabled."""
        return len(self._vision.get("enabled") or [])

    @property
    def extra_state_attributes(self) -> dict[str, Any]:
        """Expose enabled class names and the latest detections."""
        classes = {item.get("id"): item.get("name") for item in self._vision.get("classes") or []}
        names = [classes.get(class_id, str(class_id)) for class_id in self._vision.get("enabled") or []]
        detections = [
            {
                "label": item.get("label"),
                "confidence": item.get("confidence"),
            }
            for item in self._vision.get("detections") or []
        ]
        return {"enabled_classes": names, "recent_detections": detections}
