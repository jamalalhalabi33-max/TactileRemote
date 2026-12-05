package com.example.storage

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.model.TvBrand
import com.example.model.TvDevice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject

val Context.dataStore: DataStore<Preferences> by preferencesDataStore(name = "tactile_settings")

class TvStorage(private val context: Context) {
    private val keyLastUsedId = stringPreferencesKey("last_used_device_id")
    private val keySavedDevices = stringPreferencesKey("saved_devices_json")
    private val keyLgClientKeys = stringPreferencesKey("lg_client_keys_json")
    private val keyLgPorts = stringPreferencesKey("lg_ports_json")
    private val keyAtvCert = stringPreferencesKey("atv_client_cert_der")
    private val keyAtvKey = stringPreferencesKey("atv_client_key_der")
    private val keyIsDarkTheme = booleanPreferencesKey("manual_is_dark_theme")

    val isDarkThemeFlow: Flow<Boolean> = context.dataStore.data
        .map { preferences -> preferences[keyIsDarkTheme] ?: true }
        .distinctUntilChanged()

    suspend fun setDarkTheme(isDark: Boolean) {
        context.dataStore.edit { preferences ->
            preferences[keyIsDarkTheme] = isDark
        }
    }

    val savedDevicesFlow: Flow<List<TvDevice>> = context.dataStore.data
        .map { preferences ->
            val jsonStr = preferences[keySavedDevices] ?: "[]"
            val keyMap = parseStringMap(preferences[keyLgClientKeys])
            val portMap = parseIntMap(preferences[keyLgPorts])
            parseDevices(jsonStr).map { dev ->
                enrichFromMaps(dev, keyMap, portMap)
            }
        }
        .distinctUntilChanged()
        .flowOn(Dispatchers.Default)

    val lastUsedDeviceIdFlow: Flow<String?> = context.dataStore.data
        .map { preferences -> preferences[keyLastUsedId] }
        .distinctUntilChanged()

    suspend fun getLastUsedDevice(): TvDevice? {
        val devices = savedDevicesFlow.first().filterNot { com.example.discovery.NetworkUtils.isSelfIp(it.ip) }
        val lastId = lastUsedDeviceIdFlow.first()
        return devices.firstOrNull { it.id == lastId } ?: devices.firstOrNull()
    }

    suspend fun resolveDevice(device: TvDevice): TvDevice {
        val prefs = context.dataStore.data.first()
        val existing = parseDevices(prefs[keySavedDevices] ?: "[]")
        val keyMap = parseStringMap(prefs[keyLgClientKeys])
        val portMap = parseIntMap(prefs[keyLgPorts])

        val matched = findMatchingDevice(existing, device)
        val merged = if (matched != null) {
            val mergedKey = device.clientKey?.takeIf { it.isNotBlank() }
                ?: matched.clientKey?.takeIf { it.isNotBlank() }
                ?: lookupKey(keyMap, device, matched)
            val mergedPort = lookupPort(portMap, device, matched)
                ?: if (matched.port == 3000 || matched.port == 3001) matched.port else device.port
            val mergedCustom = device.customName ?: matched.customName
            val mergedName = mergedCustom ?: (if (matched.customName != null) matched.name else device.name.ifBlank { matched.name })
            val mergedUuid = device.uuid ?: matched.uuid
            device.copy(
                id = matched.id,
                name = mergedName,
                port = mergedPort,
                clientKey = mergedKey,
                customName = mergedCustom,
                uuid = mergedUuid
            )
        } else {
            val storedKey = device.clientKey?.takeIf { it.isNotBlank() } ?: lookupKey(keyMap, device, null)
            val storedPort = lookupPort(portMap, device, null) ?: device.port
            device.copy(
                clientKey = storedKey,
                port = storedPort
            )
        }
        return merged
    }

    suspend fun saveDevice(device: TvDevice) {
        if (com.example.discovery.NetworkUtils.isSelfIp(device.ip)) return
        context.dataStore.edit { preferences ->
            val existing = parseDevices(preferences[keySavedDevices] ?: "[]").toMutableList()
            val keyMap = parseStringMap(preferences[keyLgClientKeys]).toMutableMap()
            val portMap = parseIntMap(preferences[keyLgPorts]).toMutableMap()

            val index = findMatchingIndex(existing, device)
            val finalDevice: TvDevice
            if (index >= 0) {
                val old = existing[index]
                val mergedKey = device.clientKey?.takeIf { it.isNotBlank() }
                    ?: old.clientKey?.takeIf { it.isNotBlank() }
                    ?: lookupKey(keyMap, device, old)
                val mergedCustom = device.customName ?: old.customName
                val mergedName = mergedCustom ?: (if (old.customName != null) old.name else (if (device.name.isNotBlank()) device.name else old.name))
                val mergedUuid = device.uuid ?: old.uuid
                val mergedPort = lookupPort(portMap, device, old)
                    ?: if (device.port != 3001 && device.port != 6466) device.port else old.port
                finalDevice = device.copy(
                    id = device.id.ifBlank { old.id },
                    name = mergedName,
                    port = mergedPort,
                    clientKey = mergedKey,
                    customName = mergedCustom,
                    uuid = mergedUuid
                )
                existing[index] = finalDevice
            } else {
                val storedKey = device.clientKey?.takeIf { it.isNotBlank() } ?: lookupKey(keyMap, device, null)
                val storedPort = lookupPort(portMap, device, null) ?: device.port
                finalDevice = device.copy(
                    clientKey = storedKey,
                    port = storedPort
                )
                existing.add(finalDevice)
            }

            if (!finalDevice.clientKey.isNullOrBlank()) {
                storeKeysForDevice(keyMap, finalDevice, finalDevice.clientKey)
                preferences[keyLgClientKeys] = serializeStringMap(keyMap)
            }
            preferences[keySavedDevices] = serializeDevices(existing)
            preferences[keyLastUsedId] = finalDevice.id
        }
    }

    suspend fun renameDevice(deviceId: String, newName: String) {
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) return
        context.dataStore.edit { preferences ->
            val existing = parseDevices(preferences[keySavedDevices] ?: "[]").toMutableList()
            val index = existing.indexOfFirst { it.id == deviceId || it.ip == deviceId }
            if (index >= 0) {
                existing[index] = existing[index].copy(
                    name = trimmed,
                    customName = trimmed
                )
                preferences[keySavedDevices] = serializeDevices(existing)
            }
        }
    }

    suspend fun saveClientKey(device: TvDevice, clientKey: String?) {
        if (com.example.discovery.NetworkUtils.isSelfIp(device.ip)) return
        context.dataStore.edit { preferences ->
            val existing = parseDevices(preferences[keySavedDevices] ?: "[]").toMutableList()
            val keyMap = parseStringMap(preferences[keyLgClientKeys]).toMutableMap()
            val keyToStore = clientKey?.takeIf { it.isNotBlank() }

            val index = findMatchingIndex(existing, device)
            if (index >= 0) {
                val updated = existing[index].copy(
                    clientKey = keyToStore,
                    uuid = existing[index].uuid ?: device.uuid
                )
                existing[index] = updated
                if (keyToStore != null) {
                    storeKeysForDevice(keyMap, updated, keyToStore)
                } else {
                    removeKeysForDevice(keyMap, updated)
                }
            } else if (keyToStore != null) {
                val inserted = device.copy(clientKey = keyToStore)
                existing.add(inserted)
                storeKeysForDevice(keyMap, inserted, keyToStore)
            } else {
                removeKeysForDevice(keyMap, device)
            }

            preferences[keyLgClientKeys] = serializeStringMap(keyMap)
            preferences[keySavedDevices] = serializeDevices(existing)
        }
    }

    suspend fun updateClientKey(deviceId: String, clientKey: String?) {
        context.dataStore.edit { preferences ->
            val existing = parseDevices(preferences[keySavedDevices] ?: "[]").toMutableList()
            val keyMap = parseStringMap(preferences[keyLgClientKeys]).toMutableMap()
            val index = existing.indexOfFirst { it.id == deviceId || it.ip == deviceId || it.uuid == deviceId }
            val keyToStore = if (clientKey.isNullOrEmpty()) null else clientKey
            if (index >= 0) {
                val updated = existing[index].copy(clientKey = keyToStore)
                existing[index] = updated
                if (keyToStore != null) {
                    storeKeysForDevice(keyMap, updated, keyToStore)
                } else {
                    removeKeysForDevice(keyMap, updated)
                }
                preferences[keyLgClientKeys] = serializeStringMap(keyMap)
                preferences[keySavedDevices] = serializeDevices(existing)
            }
        }
    }

    suspend fun saveResolvedPort(device: TvDevice, port: Int) {
        if (com.example.discovery.NetworkUtils.isSelfIp(device.ip)) return
        context.dataStore.edit { preferences ->
            val existing = parseDevices(preferences[keySavedDevices] ?: "[]").toMutableList()
            val portMap = parseIntMap(preferences[keyLgPorts]).toMutableMap()
            val index = findMatchingIndex(existing, device)
            if (index >= 0) {
                val updated = existing[index].copy(port = port)
                existing[index] = updated
                storePortsForDevice(portMap, updated, port)
                preferences[keySavedDevices] = serializeDevices(existing)
            } else {
                storePortsForDevice(portMap, device, port)
            }
            preferences[keyLgPorts] = serializeIntMap(portMap)
        }
    }

    suspend fun setLastUsedId(id: String) {
        context.dataStore.edit { preferences ->
            preferences[keyLastUsedId] = id
        }
    }

    suspend fun removeDevice(id: String) {
        context.dataStore.edit { preferences ->
            val existing = parseDevices(preferences[keySavedDevices] ?: "[]").toMutableList()
            val toRemove = existing.filter { it.id == id }
            existing.removeAll { it.id == id }

            val keyMap = parseStringMap(preferences[keyLgClientKeys]).toMutableMap()
            val portMap = parseIntMap(preferences[keyLgPorts]).toMutableMap()
            for (dev in toRemove) {
                removeKeysForDevice(keyMap, dev)
                removePortsForDevice(portMap, dev)
            }
            keyMap.remove(id)
            keyMap.remove("id:$id")
            portMap.remove(id)
            portMap.remove("id:$id")

            preferences[keyLgClientKeys] = serializeStringMap(keyMap)
            preferences[keyLgPorts] = serializeIntMap(portMap)
            preferences[keySavedDevices] = serializeDevices(existing)
            if (preferences[keyLastUsedId] == id) {
                preferences[keyLastUsedId] = existing.firstOrNull()?.id ?: ""
            }
        }
    }

    suspend fun getAtvCredentials(): Pair<String?, String?> {
        val prefs = context.dataStore.data.first()
        return Pair(prefs[keyAtvCert], prefs[keyAtvKey])
    }

    suspend fun saveAtvCredentials(certDerB64: String, keyDerB64: String) {
        context.dataStore.edit { preferences ->
            preferences[keyAtvCert] = certDerB64
            preferences[keyAtvKey] = keyDerB64
        }
    }

    private fun findMatchingIndex(list: List<TvDevice>, target: TvDevice): Int {
        if (!target.uuid.isNullOrBlank()) {
            val byUuid = list.indexOfFirst { !it.uuid.isNullOrBlank() && it.uuid.equals(target.uuid, ignoreCase = true) }
            if (byUuid >= 0) return byUuid
        }
        val byId = list.indexOfFirst { it.id == target.id }
        if (byId >= 0) return byId
        return list.indexOfFirst { it.brand == target.brand && it.ip.equals(target.ip, ignoreCase = true) }
    }

    private fun findMatchingDevice(list: List<TvDevice>, target: TvDevice): TvDevice? {
        val idx = findMatchingIndex(list, target)
        return if (idx >= 0) list[idx] else null
    }

    private fun deviceKeys(device: TvDevice): List<String> {
        val keys = mutableListOf<String>()
        if (!device.uuid.isNullOrBlank()) {
            keys.add("uuid:${device.uuid.lowercase()}")
        }
        if (device.id.isNotBlank()) {
            keys.add("id:${device.id}")
            keys.add(device.id)
        }
        if (device.ip.isNotBlank()) {
            keys.add("ip:${device.brand.name}:${device.ip}")
            keys.add("${device.brand.name}_${device.ip}")
        }
        return keys
    }

    private fun storeKeysForDevice(map: MutableMap<String, String>, device: TvDevice, clientKey: String) {
        for (k in deviceKeys(device)) {
            map[k] = clientKey
        }
    }

    private fun removeKeysForDevice(map: MutableMap<String, String>, device: TvDevice) {
        for (k in deviceKeys(device)) {
            map.remove(k)
        }
    }

    private fun storePortsForDevice(map: MutableMap<String, Int>, device: TvDevice, port: Int) {
        for (k in deviceKeys(device)) {
            map[k] = port
        }
    }

    private fun removePortsForDevice(map: MutableMap<String, Int>, device: TvDevice) {
        for (k in deviceKeys(device)) {
            map.remove(k)
        }
    }

    private fun lookupKey(map: Map<String, String>, primary: TvDevice, secondary: TvDevice?): String? {
        for (k in deviceKeys(primary)) {
            map[k]?.takeIf { it.isNotBlank() }?.let { return it }
        }
        if (secondary != null) {
            for (k in deviceKeys(secondary)) {
                map[k]?.takeIf { it.isNotBlank() }?.let { return it }
            }
        }
        return null
    }

    private fun lookupPort(map: Map<String, Int>, primary: TvDevice, secondary: TvDevice?): Int? {
        for (k in deviceKeys(primary)) {
            map[k]?.let { return it }
        }
        if (secondary != null) {
            for (k in deviceKeys(secondary)) {
                map[k]?.let { return it }
            }
        }
        return null
    }

    private fun enrichFromMaps(
        device: TvDevice,
        keyMap: Map<String, String>,
        portMap: Map<String, Int>
    ): TvDevice {
        val key = device.clientKey?.takeIf { it.isNotBlank() } ?: lookupKey(keyMap, device, null)
        val port = lookupPort(portMap, device, null) ?: device.port
        return if (key != device.clientKey || port != device.port) {
            device.copy(clientKey = key, port = port)
        } else {
            device
        }
    }

    private fun parseStringMap(json: String?): Map<String, String> {
        if (json.isNullOrBlank()) return emptyMap()
        val map = mutableMapOf<String, String>()
        try {
            val obj = JSONObject(json)
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = obj.optString(k)
                if (v.isNotBlank()) map[k] = v
            }
        } catch (_: Exception) {}
        return map
    }

    private fun serializeStringMap(map: Map<String, String>): String {
        val obj = JSONObject()
        for ((k, v) in map) {
            obj.put(k, v)
        }
        return obj.toString()
    }

    private fun parseIntMap(json: String?): Map<String, Int> {
        if (json.isNullOrBlank()) return emptyMap()
        val map = mutableMapOf<String, Int>()
        try {
            val obj = JSONObject(json)
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = obj.optInt(k, -1)
                if (v > 0) map[k] = v
            }
        } catch (_: Exception) {}
        return map
    }

    private fun serializeIntMap(map: Map<String, Int>): String {
        val obj = JSONObject()
        for ((k, v) in map) {
            obj.put(k, v)
        }
        return obj.toString()
    }

    private fun parseDevices(json: String): List<TvDevice> {
        val list = mutableListOf<TvDevice>()
        try {
            val array = JSONArray(json)
            for (i in 0 until array.length()) {
                val obj = array.getJSONObject(i)
                val brand = try {
                    TvBrand.valueOf(obj.getString("brand"))
                } catch (e: Exception) {
                    TvBrand.LG_WEBOS
                }
                val customName = if (obj.has("customName") && !obj.isNull("customName")) {
                    obj.getString("customName").takeIf { it.isNotBlank() }
                } else null
                val rawName = obj.getString("name")
                val finalName = customName ?: com.example.discovery.TvDiscoveryManager.decodeDeviceName(rawName)
                val uuid = if (obj.has("uuid") && !obj.isNull("uuid")) {
                    obj.getString("uuid").takeIf { it.isNotBlank() }
                } else null
                list.add(
                    TvDevice(
                        id = obj.getString("id"),
                        name = finalName,
                        ip = obj.getString("ip"),
                        brand = brand,
                        port = obj.optInt("port", if (brand == TvBrand.LG_WEBOS) 3001 else 6466),
                        clientKey = if (obj.has("clientKey") && !obj.isNull("clientKey")) obj.getString("clientKey") else null,
                        customName = customName,
                        uuid = uuid
                    )
                )
            }
        } catch (e: Exception) {
            // Ignore corrupted JSON
        }
        return list.filterNot { com.example.discovery.NetworkUtils.isSelfIp(it.ip) }
    }

    private fun serializeDevices(devices: List<TvDevice>): String {
        val array = JSONArray()
        for (device in devices) {
            val obj = JSONObject()
            obj.put("id", device.id)
            obj.put("name", device.name)
            obj.put("ip", device.ip)
            obj.put("brand", device.brand.name)
            obj.put("port", device.port)
            if (device.clientKey != null) {
                obj.put("clientKey", device.clientKey)
            }
            if (!device.customName.isNullOrEmpty()) {
                obj.put("customName", device.customName)
            }
            if (!device.uuid.isNullOrEmpty()) {
                obj.put("uuid", device.uuid)
            }
            array.put(obj)
        }
        return array.toString()
    }
}
