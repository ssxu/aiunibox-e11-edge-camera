"""Scene selector for AIUniBOX-E11."""

from __future__ import annotations

from homeassistant.components.select import SelectEntity
from homeassistant.config_entries import ConfigEntry
from homeassistant.core import HomeAssistant
from homeassistant.helpers.entity_platform import AddConfigEntryEntitiesCallback

from . import E11RuntimeData
from .entity import E11Entity

OPTIONS = ("日间", "夜间", "自动")
SENSITIVITY_OPTIONS = ("低", "中", "高")


async def async_setup_entry(
    hass: HomeAssistant,
    entry: ConfigEntry,
    async_add_entities: AddConfigEntryEntitiesCallback,
) -> None:
    """Set up scene and motion sensitivity selectors."""
    runtime = entry.runtime_data
    async_add_entities(
        [E11SceneSelect(runtime), E11MotionSensitivitySelect(runtime)]
    )


class E11SceneSelect(E11Entity, SelectEntity):
    """Select day, night or automatic scene mode."""

    _attr_name = "夜视场景"
    _attr_options = list(OPTIONS)
    _attr_icon = "mdi:theme-light-dark"

    def __init__(self, runtime: E11RuntimeData) -> None:
        super().__init__(runtime, "scene")

    @property
    def current_option(self) -> str:
        """Return current scene name."""
        mode = int((self.coordinator.data or {}).get("sceneMode", 2))
        return OPTIONS[max(0, min(2, mode))]

    async def async_select_option(self, option: str) -> None:
        """Apply scene mode."""
        await self.runtime.client.async_scene(OPTIONS.index(option))
        await self._async_refresh()


class E11MotionSensitivitySelect(E11Entity, SelectEntity):
    """Choose how easily motion detection triggers."""

    _attr_name = "移动侦测灵敏度"
    _attr_options = list(SENSITIVITY_OPTIONS)
    _attr_icon = "mdi:tune-vertical"

    def __init__(self, runtime: E11RuntimeData) -> None:
        super().__init__(runtime, "motion_sensitivity")

    @property
    def current_option(self) -> str:
        """Return the current sensitivity name."""
        value = int((self.coordinator.data or {}).get("motionSensitivity", 1))
        return SENSITIVITY_OPTIONS[max(0, min(2, value))]

    async def async_select_option(self, option: str) -> None:
        """Apply sensitivity level."""
        await self.runtime.client.async_motion(
            sensitivity=SENSITIVITY_OPTIONS.index(option)
        )
        await self._async_refresh()
