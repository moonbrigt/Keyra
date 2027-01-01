add_library(usermod_keyra_rssi INTERFACE)
target_sources(usermod_keyra_rssi INTERFACE ${CMAKE_CURRENT_LIST_DIR}/keyra_rssi.c)
target_link_libraries(usermod INTERFACE usermod_keyra_rssi)
