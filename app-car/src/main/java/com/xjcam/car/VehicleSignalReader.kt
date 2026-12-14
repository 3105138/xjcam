package com.xjcam.car

import android.content.Context
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Modifier
import java.util.Locale

/** ECARX car_signal first, Android Automotive VHAL second. */
internal class VehicleSignalReader(context: Context) {
    private val app = context.applicationContext

    data class VehicleState(
        val inPark: Boolean,
        val driverDoorOpen: Boolean,
        val gearRaw: String,
        val doorRaw: String,
        val source: String
    )

    fun readState(): VehicleState {
        val ecarx = runCatching { readEcarx() }
        if (ecarx.isSuccess) return ecarx.getOrThrow()
        val standard = runCatching { readAndroidCar() }
        if (standard.isSuccess) return standard.getOrThrow()
        throw IllegalStateException(
            "ECARX car_signal失败[§{ecarx.exceptionOrNull()?.message}]；Android CarProperty失败[§{standard.exceptionOrNull()?.message}]",
            standard.exceptionOrNull()
        )
    }

    private fun readEcarx(): VehicleState {
        val binder = getBinder("car_signal")
        val stub = Class.forName("ecarx.car.hardware.property.IECarXCarProperty\$Stub")
        val asInterface = stub.methods.firstOrNull {
            it.name == "asInterface" && Modifier.isStatic(it.modifiers) &&
                it.parameterTypes.size == 1 && IBinder::class.java.isAssignableFrom(it.parameterTypes[0])
        } ?: throw IllegalStateException("找不到IECarXCarProperty.Stub.asInterface")
        val proxy = invoke { asInterface.invoke(null, binder) }
            ?: throw IllegalStateException("car_signal AIDL代理为空")

        val targets = mutableListOf<Any>(proxy, binder)
        val carClass = runCatching { Class.forName("ecarx.car.ECarXCar") }.getOrNull()
        if (carClass != null) {
            allMethods(carClass).filter { it.name == "createCar" && Modifier.isStatic(it.modifiers) }
                .forEach { callDefaults(it, null, null)?.let(targets::add) }
        }

        val expanded = targets.toMutableList()
        for (target in targets) {
            for (method in allMethods(target.javaClass)) {
                if (method.name == "getCarService" && method.parameterTypes.isEmpty()) {
                    invoke { method.invoke(target) }?.let(expanded::add)
                }
                if (method.name == "getCarManager" &&
                    method.parameterTypes.contentEquals(arrayOf(String::class.java))
                ) {
                    listOf("ecarx_property", "property", "car_property").forEach { key ->
                        invoke { method.invoke(target, key) }?.let(expanded::add)
                    }
                }
            }
        }
        runCatching { Class.forName("ecarx.car.hardware.property.ECarXCarPropertyManagerBase") }
            .getOrNull()?.let { managerClass ->
                construct(managerClass, expanded)?.let(expanded::add)
            }

        val gear = readNamed(expanded, "getGearLvrIndcn")
            ?: throw IllegalStateException("ECARX对象没有getGearLvrIndcn")
        val door = readNamed(expanded, "getDoorDrvrSts")
            ?: throw IllegalStateException("ECARX对象没有getDoorDrvrSts")
        val gearRaw = gear.toString()
        val doorRaw = door.toString()
        val parked = isPark(gear) ?: throw IllegalStateException("挡位值无法判定P挡：$gearRaw")
        val open = isDoorOpen(door) ?: throw IllegalStateException("主驾门值无法判定开关：$doorRaw")
        return VehicleState(parked, open, gearRaw, doorRaw, "ECARX car_signal")
    }

    private fun getBinder(name: String): IBinder {
        val manager = Class.forName("android.os.ServiceManager")
        val method = manager.declaredMethods.firstOrNull {
            it.name == "getService" && Modifier.isStatic(it.modifiers) &&
                it.parameterTypes.contentEquals(arrayOf(String::class.java))
        } ?: throw IllegalStateException("ServiceManager.getService不可用")
        return invoke { method.invoke(null, name) } as? IBinder
            ?: throw IllegalStateException("系统没有注册car_signal服务")
    }

    private fun readNamed(targets: List<Any>, name: String): Any? {
        for (target in targets.distinctBy { System.identityHashCode(it) }) {
            for (method in allMethods(target.javaClass).filter { it.name == name }) {
                callDefaults(method, target, name)?.let { return unwrap(it) }
            }
        }
        val key = if (name == "getGearLvrIndcn") "GearLvrIndcn" else "DoorDrvrSts"
        val generic = setOf("getProperty", "getIntProperty", "getStringProperty", "getValue", "getSignal")
        for (target in targets.distinctBy { System.identityHashCode(it) }) {
            for (method in allMethods(target.javaClass).filter { it.name in generic }) {
                callDefaults(method, target, key)?.let { return unwrap(it) }
            }
        }
        return null
    }

    private fun callDefaults(method: java.lang.reflect.Method, receiver: Any?, key: String?): Any? {
        val args = arrayOfNulls<Any>(method.parameterTypes.size)
        for (i in method.parameterTypes.indices) {
            val type = method.parameterTypes[i]
            args[i] = when {
                type.isAssignableFrom(app.javaClass) -> app
                IBinder::class.java.isAssignableFrom(type) -> runCatching { getBinder("car_signal") }.getOrNull()
                type == String::class.java -> key ?: "car_signal"
                type == Int::class.javaPrimitiveType || type == Int::class.javaObjectType -> 0
                type == Boolean::class.javaPrimitiveType || type == Boolean::class.javaObjectType -> false
                type == Handler::class.java -> Handler(Looper.getMainLooper())
                else -> null
            }
            if (args[i] == null && type.isPrimitive) return null
        }
        return runCatching { invoke { method.invoke(receiver, *args) } }.getOrNull()
    }

    private fun construct(clazz: Class<*>, known: List<Any>): Any? {
        for (ctor in clazz.declaredConstructors.sortedBy { it.parameterTypes.size }) {
            val args = arrayOfNulls<Any>(ctor.parameterTypes.size)
            var valid = true
            for (i in ctor.parameterTypes.indices) {
                val type = ctor.parameterTypes[i]
                args[i] = known.firstOrNull { type.isAssignableFrom(it.javaClass) } ?: when {
                    type.isAssignableFrom(app.javaClass) -> app
                    IBinder::class.java.isAssignableFrom(type) -> runCatching { getBinder("car_signal") }.getOrNull()
                    type == String::class.java -> "car_signal"
                    type == Int::class.javaPrimitiveType || type == Int::class.javaObjectType -> 0
                    type == Handler::class.java -> Handler(Looper.getMainLooper())
                    else -> null
                }
                if (args[i] == null && (type.isPrimitive || type.isInterface)) valid = false
            }
            if (!valid) continue
            val value = runCatching {
                ctor.isAccessible = true
                ctor.newInstance(*args)
            }.getOrNull()
            if (value != null) return value
        }
        return null
    }

    private fun allMethods(clazz: Class<*>): List<java.lang.reflect.Method> {
        val result = mutableListOf<java.lang.reflect.Method>()
        var type: Class<*>? = clazz
        while (type != null) {
            val current = type
            result += runCatching { current.declaredMethods.toList() }.getOrDefault(emptyList())
            type = current.superclass
        }
        result += runCatching { clazz.methods.toList() }.getOrDefault(emptyList())
        return result.distinctBy { it.name + it.parameterTypes.joinToString { p -> p.name } }
    }

    private fun unwrap(value: Any?): Any? {
        if (value == null || value is Number || value is Boolean || value is String) return value
        for (name in listOf("getValue", "getIntValue", "getStringValue", "getBooleanValue", "getData")) {
            val getter = allMethods(value.javaClass).firstOrNull {
                it.name == name && it.parameterTypes.isEmpty()
            } ?: continue
            val raw = runCatching { invoke { getter.invoke(value) } }.getOrNull()
            if (raw != null && raw !== value) return unwrap(raw)
        }
        return value.toString()
    }

    private fun isPark(value: Any?): Boolean? {
        if (value is Number) return null // ECARX numeric gear enums must not be guessed.
        return when (value.toString().trim().uppercase(Locale.ROOT)) {
            "P", "PARK", "GEAR_PARK", "GEAR_SELECTION_PARK" -> true
            "R", "REVERSE", "N", "NEUTRAL", "D", "DRIVE", "S", "SPORT", "L" -> false
            else -> null
        }
    }

    private fun isDoorOpen(value: Any?): Boolean? {
        if (value is Boolean) return value
        if (value is Number) return value.toInt() != 0
        return when (value.toString().trim().uppercase(Locale.ROOT)) {
            "1", "TRUE", "OPEN", "OPENED", "ON", "UNLATCHED" -> true
            "0", "FALSE", "CLOSED", "CLOSE", "SHUT", "OFF", "LATCHED" -> false
            else -> null
        }
    }

    private fun readAndroidCar(): VehicleState {
        val carClass = Class.forName("android.car.Car")
        val factory = carClass.methods.firstOrNull {
            it.name == "createCar" && Modifier.isStatic(it.modifiers) &&
                it.parameterTypes.size == 1 && Context::class.java.isAssignableFrom(it.parameterTypes[0])
        } ?: throw IllegalStateException("未提供android.car.Car.createCar")
        val car = invoke { factory.invoke(null, app) } ?: throw IllegalStateException("Android Car Service不可用")
        try {
            val managerMethod = allMethods(car.javaClass).firstOrNull {
                it.name == "getCarManager" && it.parameterTypes.contentEquals(arrayOf(String::class.java))
            } ?: throw IllegalStateException("不支持getCarManager")
            val manager = invoke { managerMethod.invoke(car, "property") }
                ?: throw IllegalStateException("CarPropertyManager不可用")
            val gear = readInt(manager, 289408000, 0)
            val door = readInt(manager, 373295872, 1)
            return VehicleState(gear == 4, door > 0, gear.toString(), door.toString(), "Android CarProperty")
        } finally {
            runCatching {
                allMethods(car.javaClass).firstOrNull { it.name == "disconnect" && it.parameterTypes.isEmpty() }
                    ?.invoke(car)
            }
        }
    }

    private fun readInt(manager: Any, id: Int, area: Int): Int {
        val methods = allMethods(manager.javaClass)
        val direct = methods.firstOrNull { it.name == "getIntProperty" && it.parameterTypes.size == 2 }
        if (direct != null) return (invoke { direct.invoke(manager, id, area) } as? Number)?.toInt()
            ?: throw IllegalStateException("车辆属性${id}非整数")
        val typed = methods.firstOrNull {
            it.name == "getProperty" && it.parameterTypes.size == 3 && it.parameterTypes[0] == Class::class.java
        } ?: throw IllegalStateException("CarPropertyManager无读取方法")
        val result = invoke { typed.invoke(manager, Integer::class.javaObjectType, id, area) }
            ?: throw IllegalStateException("车辆属性${id}不可用")
        if (result is Number) return result.toInt()
        val getter = allMethods(result.javaClass).firstOrNull {
            it.name == "getValue" && it.parameterTypes.isEmpty()
        } ?: throw IllegalStateException("车辆属性${id}格式未知")
        return (invoke { getter.invoke(result) } as? Number)?.toInt()
            ?: throw IllegalStateException("车辆属性${id}无数值")
    }

    fun close() {
        // Binder handles are short-lived reflection proxies; no persistent client is held.
    }

    private fun invoke(block: () -> Any?): Any? {
        try { return block() } catch (e: InvocationTargetException) { throw e.targetException }
    }
}
