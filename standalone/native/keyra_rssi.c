// Only called by the board main loop. Do not run synchronous HCI work in a BLE IRQ.
// The ESP-IDF ELF target also compiles user modules outside the component.
// Both translation units must use the ESP port's NimBLE layout.
#ifndef ESP_PLATFORM
#define ESP_PLATFORM 1
#endif
#include "py/runtime.h"
#include "host/ble_gap.h"
#include <string.h>

static bool secure_peer(uint16_t handle, struct ble_gap_conn_desc *conn) {
    return ble_gap_conn_find(handle, conn) == 0 &&
        conn->conn_handle == handle && conn->sec_state.encrypted &&
        conn->sec_state.authenticated && conn->sec_state.bonded &&
        conn->sec_state.key_size >= 16;
}

static mp_obj_t keyra_read(mp_obj_t arg) {
    mp_int_t handle = mp_obj_get_int(arg);
    if (handle < 0 || handle > 0x0eff) {
        return mp_const_none;
    }
    struct ble_gap_conn_desc before, after;
    int8_t dbm = 127;
    if (!secure_peer(handle, &before) || ble_gap_conn_rssi(handle, &dbm) != 0 ||
        dbm >= 0 || dbm < -127 || !secure_peer(handle, &after) ||
        before.peer_id_addr.type != after.peer_id_addr.type ||
        memcmp(before.peer_id_addr.val, after.peer_id_addr.val, 6) != 0) {
        return mp_const_none;
    }
    return MP_OBJ_NEW_SMALL_INT(dbm);
}
static MP_DEFINE_CONST_FUN_OBJ_1(keyra_read_obj, keyra_read);

static const mp_rom_map_elem_t keyra_globals_table[] = {
    { MP_ROM_QSTR(MP_QSTR___name__), MP_ROM_QSTR(MP_QSTR_keyra_rssi) },
    { MP_ROM_QSTR(MP_QSTR_read), MP_ROM_PTR(&keyra_read_obj) },
};
static MP_DEFINE_CONST_DICT(keyra_globals, keyra_globals_table);
const mp_obj_module_t keyra_rssi_module = {
    .base = { &mp_type_module },
    .globals = (mp_obj_dict_t *)&keyra_globals,
};
MP_REGISTER_MODULE(MP_QSTR_keyra_rssi, keyra_rssi_module);
