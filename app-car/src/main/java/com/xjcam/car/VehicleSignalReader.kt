package com.xjcam.car

import android.content.Context
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Modifier
import java.util.Locale

/**
 * ECARX vehicle source follows LingShi V3.0.38:
 * ServiceManager("ecarxcar_service") -> IECarXCar.Stub.asInterface()
 * -> getCarService("car_signal") -> IECarXCarProperty.Stub.asInterface().
 *
 * This does not fall back to Android CarProperty DOOR_POS, which caused the
 * CONTROL_CAR_DOORS denial on this head unit.
 */
internal class VehicleSignalReader(context: Context) {
    private val app = context.applicationContext
    private var targets: List<Any>? = null
    private var lastDiagnostic = "ECARX service has not been connected"

    data class VehicleState(
        val inPark: Boolean,
        val driverDoorOpen: Boolean,
        val gearRaw: String,
        val doorRaw: String,
        val source: String
    )

    @Synchronized
    fun readState(): VehicleState {
        val connected = targets ?: connectLingShiRoute().also { targets = it }
        val gear = readZeroArgGetter(connected, "getGearLvrIndcn")
            ?: throw IllegalStateException("$lastDiagnostic；未找到 getGearLvrIndcn()")
        val door = readZeroArgGetter(connected, "getDoorDrvrSts")
            ?: throw IllegalStateException("$lastDiagnostic；未找到 getDoorDrvrSts()")

        val gearRaw = stringify(gear)
        val doorRaw = stringify(door)
        val parked = parsePark(gear)
            ?: throw IllegalStateException("ECARX getGearLvrIndcn 返回无法识别的挡位：$gearRaw")
        val doorOpen = parseDoor(door)
            ?: throw IllegalStateException("ECARX getDoorDrvrSts 返回无法识别的主驾车门状态：$doorRaw")
        return VehicleState(parked, doorOpen, gearRaw, doorRaw, "ECARX car_signal")
    }

    private fun connectLingShiRoute(): List<Any> {
        val all = mutableListOf<Any>()

        // 1. Root ECARX binder service.
        val rootBinder = getServiceBinder("ecarxcar_service")
        val carStub = Class.forName("ecarx.car.IECarXCar\$Stub")
        val carProxy = callAsInterface(carStub, rootBinder)
        all += carProxy

        // 2. Invoke getCarService("car_signal") on IECarXCar.
        val carSignal = invokeStringMethod(carProxy, "getCarService", "car_signal")
            ?: throw IllegalStateException("已连接 ecarxcar_service，但 getCarService(\"car_signal\") 返回空")
        all += carSignal

        // 3. Convert returned Binder to IECarXCarProperty.
        if (carSignal is IBinder) {
            val propertyStub = Class.forName("ecarx.car.hardware.property.IECarXCarProperty\$Stub")
            all += callAsInterface(propertyStub, carSignal)
        }

        // SDK wrapper path also observed in LingShi.
        val sdkCarClass = runCatching { Class.forName("ecarx.car.ECarXCar") }.getOrNull()
        if (sdkCarClass != null) {
            val createCar = allMethods(sdkCarClass).firstOrNull {
                it.name == "createCar" && Modifier.isStatic(it.modifiers) &&
                    it.parameterTypes.size == 1 &&
                    Context::class.java.isAssignableFrom(it.parameterTypes[0])
            }
            if (createCar != null) {
                val sdkCar = runCatching { invoke(createCar, null, app) }.getOrNull()
                if (sdkCar != null) {
                    all += sdkCar
                    for (serviceName in listOf("ecarx_property", "property", "car_property")) {
                        runCatching { invokeStringMethod(sdkCar, "getCarManager", serviceName) }
                            .getOrNull()?.let(all::add)
                    }
                }
            }
        }

        // LingShi creates this manager using Handler(Looper.getMainLooper()).
        val managerClass = runCatching {
            Class.forName("ecarx.car.hardware.property.ECarXCarPropertyManagerBase")
        }.getOrNull()
        if (managerClass != null) instantiateHandlerManager(managerClass)?.let(all::add)

        // LingShi probes the ECARX CarSensor adapter as another source.
        val sensorClass = runCatching {
            Class.forName("com.ecarx.xui.adaptapi.car.sensor.CarSensor")
        }.getOrNull()
        if (sensorClass != null) {
            val createSensor = allMethods(sensorClass).firstOrNull {
                it.name == "create" && Modifier.isStatic(it.modifiers) &&
                    it.parameterTypes.size == 1 &&
                    Context::class.java.isAssignableFrom(it.parameterTypes[0])
            }
            if (createSensor != null) {
                runCatching { invoke(createSensor, null, app) }.getOrNull()?.let(all::add)
            }
        }

        val unique = all.distinctBy { System.identityHashCode(it) }
        val available = unique.flatMap { target ->
            allMethods(target.javaClass)
                .filter { it.name.contains("Gear", true) || it.name.contains("Door", true) }
                .map { "${target.javaClass.simpleName}.${it.name}(${it.parameterTypes.joinToString { p -> p.simpleName }})" }
        }.distinct()
        lastDiagnostic = "ECARX服务链已连接：${unique.joinToString { it.javaClass.name }}"
        if (unique.none { hasNoArgGetter(it, "getGearLvrIndcn") } ||
            unique.none { hasNoArgGetter(it, "getDoorDrvrSts") }
        ) {
            throw IllegalStateException(
                "$lastDiagnostic；未发现预期的无参数getter。" +
                    if (available.isEmpty()) "" else "可见相关方法：${available.joinToString()}"
            )
        }
        return unique
    }

    private fun getServiceBinder(name: String): IBinder {
        val managerClass = Class.forName("android.os.ServiceManager")
        val getService = allMethods(managerClass).firstOrNull {
            it.name == "getService" && Modifier.isStatic(it.modifiers) &&
                it.parameterTypes.contentEquals(arrayOf(String::class.java))
        } ?: throw IllegalStateException("找不到 ServiceManager.getService(String)")
        return invoke(getService, null, name) as? IBinder
            ?: throw IllegalStateException("系统未注册根服务：$name")
    }

    private fun callAsInterface(stub: Class<*>, binder: IBinder): Any {
        val method = allMethods(stub).firstOrNull {
            it.name == "asInterface" && Modifier.isStatic(it.modifiers) &&
                it.parameterTypes.size == 1 &&
                IBinder::class.java.isAssignableFrom(it.parameterTypes[0])
        } ?: throw IllegalStateException("${stub.name} 不包含 asInterface(IBinder)")
        return invoke(method, null, binder)
            ?: throw IllegalStateException("${stub.name}.asInterface() 返回空")
    }

    private fun invokeStringMethod(target: Any, name: String, value: String): Any? {
        val method = allMethods(target.javaClass).firstOrNull {
            it.name == name && it.parameterTypes.contentEquals(arrayOf(String::class.java))
        } ?: throw IllegalStateException("${target.javaClass.name} 不包含 $name(String)")
        return invoke(method, target, value)
    }

    private fun instantiateHandlerManager(type: Class<*>): Any? {
        val handler = Handler(Looper.getMainLooper())
        for (constructor in type.constructors.sortedBy { it.parameterTypes.size }) {
            val params = constructor.parameterTypes
            val args: Array<Any?> = when {
                params.isEmpty() -> emptyArray()
                params.size == 1 && params[0].isAssignableFrom(Handler::class.java) -> arrayOf(handler)
                else -> continue
            }
            val manager = runCatching { constructor.newInstance(*args) }.getOrNull()
            if (manager != null) return manager
        }
        return null
    }

    private fun hasNoArgGetter(target: Any, name: String): Boolean =
        allMethods(target.javaClass).any { it.name == name && it.parameterTypes.isEmpty() }

    private fun readZeroArgGetter(targets: List<Any>, name: String): Any? {
        for (target in targets) {
            val getter = allMethods(target.javaClass).firstOrNull {
                it.name == name && it.parameterTypes.isEmpty()
            } ?: continue
            val raw = runCatching { invoke(getter, target) }.getOrNull() ?: continue
            return unwrap(raw)
        }
        return null
    }

    private fun unwrap(value: Any?): Any? {
        if (value == null || value is String || value is Number || value is Boolean) return value
        if (value is Enum<*>) return value.name
        for (name in listOf("getValue", "getIntValue", "getStringValue", "getBooleanValue", "getData", "getState")) {
            val getter = allMethods(value.javaClass).firstOrNull {
                it.name == name && it.parameterTypes.isEmpty()
            } ?: continue
            val nested = runCatching { invoke(getter, value) }.getOrNull()
            if (nested != null && nested !== value) return unwrap(nested)
        }
        val enumName = allMethods(value.javaClass).firstOrNull {
            it.name == "name" && it.parameterTypes.isEmpty()
        }?.let { runCatching { invoke(it, value) }.getOrNull() }
        if (enumName is String) return enumName
        return value.toString()
    }

    private fun parsePark(value: Any?): Boolean? {
        if (value is Number) return null
        return when (stringify(value).trim().uppercase(Locale.ROOT)) {
            "P", "PARK", "GEAR_PARK", "GEAR_SELECTION_PARK" -> true
            "R", "REVERSE", "N", "NEUTRAL", "D", "DRIVE", "S", "SPORT", "L" -> false
            else -> null
        }
    }

    private fun parseDoor(value: Any?): Boolean? {
        if (value is Boolean) return value
        if (value is Number) return value.toInt() != 0
        return when (stringify(value).trim().uppercase(Locale.ROOT)) {
            "1", "TRUE", "OPEN", "OPENED", "ON", "UNLATCHED" -> true
            "0", "FALSE", "CLOSED", "CLOSE", "SHUT", "OFF", "LATCHED" -> false
            else -> null
        }
    }

    private fun stringify(value: Any?): String = when (value) {
        null -> "null"
        is Enum<*> -> value.name
        else -> value.toString()
    }

    private fun allMethods(type: Class<*>): List<java.lang.reflect.Method> {
        val methods = mutableListOf<java.lang.reflect.Method>()
        var current: Class<*>? = type
        while (current != null) {
            val owner = current
            methods += runCatching { owner.declaredMethods.toList() }.getOrDefault(emptyList())
            current = owner.superclass
        }
        methods += runCatching { type.methods.toList() }.getOrDefault(emptyList())
        return methods.distinctBy { it.name + it.parameterTypes.joinToString { p -> p.name } }
    }

    private fun invoke(method: java.lang.reflect.Method, receiver: Any?, vararg args: Any?): Any? {
        try {
            return method.invoke(receiver, *args)
        } catch (error: InvocationTargetException) {
            throw error.targetException
        }
    }

    @Synchronized
    fun close() {
        targets?.forEach { target ->
            val method = allMethods(target.javaClass).firstOrNull {
                it.name == "close" && it.parameterTypes.isEmpty()
            } ?: return@forEach
            runCatching { invoke(method, target) }
        }
        targets = null
    }
}
