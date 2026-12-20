"""Constants for the AIUniBOX-M11 integration."""

from datetime import timedelta

DOMAIN = "aiunibox_m11"
DEFAULT_NAME = "AIUniBOX-M11 看护"
DEFAULT_API_PORT = 8080
DEFAULT_RTSP_PORT = 8554
DEFAULT_STEP_ANGLE = 10
DEFAULT_SPEED = 400
UPDATE_INTERVAL = timedelta(seconds=5)

CONF_API_PORT = "api_port"
CONF_RTSP_PORT = "rtsp_port"
CONF_TOKEN = "token"
