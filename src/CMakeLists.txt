# src/CMakeLists.txt  --  KriSHE Carbon firmware v2.0.0
# Main component registration for ESP-IDF.

idf_component_register(
    SRCS
        "main.c"
        "data_model.c"
        "max6675.c"
        "gnss.c"
        "kiln_state.c"
        "ble_service.c"
        "dashboard.c"
        "device_log.c"
    INCLUDE_DIRS
        "."
    REQUIRES
        freertos
        esp_wifi
        esp_http_server
        nvs_flash
        bt
        driver
        esp_timer
        esp_system
        esp_partition
        mbedtls
        esp_hw_support
        log
)
