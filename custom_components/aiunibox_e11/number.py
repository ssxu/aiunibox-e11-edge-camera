"""Number entities for AIUniBOX-E11."""

from __future__ import annotations

from homeassistant.components.number import NumberEntity, NumberMode
from homeassistant.config_entries import ConfigEntry
from homeassistant.const import UnitOfTime
from homeassistant.core import HomeAssistant
from homeassistant.helpers.entity_platform import AddConfigEntryEntitiesCallback

from . import E11RuntimeData
from .entity import E11Entity


async def async_setup_entry(
    hass: HomeAssistant,
    entry: ConfigEntry,
    async_add_entities: AddConfigEntryEntitiesCallback,
) -> None:
    """Set up clip retention days."""
    async_add_entities([E11RetentionDays(entry.runtime_data)])


class E11RetentionDays(E11Entity, NumberEntity):
    """How many days event clips are kept; 0 disables day-based expiry."""

    _attr_name = "短片保留天数"
    _attr_icon = "mdi:calendar-clock"
    _attr_native_min_value = 0
    _attr_native_max_value = 3650
    _attr_native_step = 1
    _attr_native_unit_of_measurement = UnitOfTime.DAYS
    _attr_mode = NumberMode.BOX

    def __init__(self, runtime: E11RuntimeData) -> None:
        super().__init__(runtime, "retention_days", aux=True)

    @property
    def native_value(self) -> float:
        """Return the configured retention days."""
        storage = (self.coordinator.data or {}).get("storage") or {}
        return float(storage.get("retentionDays", 0))

    async def async_set_native_value(self, value: float) -> None:
        """Persist retention days and refresh immediately."""
        await self.runtime.client.async_set_retention_days(int(value))
        await self._async_refresh()
