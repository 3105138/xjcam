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
        val probes = mutableListOf<String>()

        fun probe(label: String, operation: () -> Any?): Any? {
            return try {
                val value = operation()
                if (value == null) {
                    probes += label + "=返回空"
                } else {
                    all += value
                    probes += label + "=" + value.javaClass.name
                }
                value
            } catch (error: Throwable) {
                probes += label + "=" + rootCause(error)
                null
            }
        }

        // LingShi catches a missing root Binder service and continues with
        // its SDK/adapter routes. Do the same rather than aborting here.
        val rootBinder = probe("ServiceManager(ecarxcar_service)") {
            getServiceBinder("ecarxcar_service")
        } as? IBinder

        val carProxy = if (rootBinder != null) {
            probe("IECarXCar.asInterface") {
                val stub = Class.forName("ecarx.car.IECarXCar\$Stub")
                callAsInterface(stub, rootBinder)
            }
        } else null

        val carSignal = if (carProxy != null) {
            probe("getCarService(car_signal)") {
                invokeStringMethod(carProxy, "getCarService", "car_signal")
            }
        } else null

        if (carSignal is IBinder) {
            probe("IECarXCarProperty.asInterface") {
                val stub = Class.forName("ecarx.car.hardware.property.IECarXCarProperty\$Stub")
                callAsInterface(stub, carSignal)
            }
        }

        // Try the ECarXCar SDK route even when ServiceManager does not expose
        // ecarxcar_service to this application UID.
        val sdkCarClass = try {
            Class.forName("ecarx.car.ECarXCar")
        } catch (error: Throwable) {
            probes += "ECarXCar类=" + rootCause(error)
            null
        }
        if (sdkCarClass != null) {
            val createCar = allMethods(sdkCarClass).firstOrNull {
                it.name == "createCar" && Modifier.isStatic(it.modifiers) &&
                    it.parameterTypes.size == 1 &&
                    Context::class.java.isAssignableFrom(it.parameterTypes[0])
            }
            if (createCar == null) {
                probes += "ECarXCar.createCar(Context)=未找到"
            } else {
                val sdkCar = probe("ECarXCar.createCar(Context)") {
                    invoke(createCar, null, app)
                }
                if (sdkCar != null) {
                    for (serviceName in listOf("ecarx_property", "property", "car_property")) {
                        probe("getCarManager(" + serviceName + ")") {
                            invokeStringMethod(sdkCar, "getCarManager", serviceName)
                        }
                    }
                }
            }
        }

        // This manager constructor is explicitly referenced in LingShi's DEX.
        val managerClass = try {
            Class.forName("ecarx.car.hardware.property.ECarXCarPropertyManagerBase")
        } catch (error: Throwable) {
            probes += "ECarXCarPropertyManagerBase类=" + rootCause(error)
            null
        }
        if (managerClass != null) {
            probe("ECarXCarPropertyManagerBase(Handler)") {
                instantiateHandlerManager(managerClass)
            }
        }

        // Keep the CarSensor adapter reachable even when the root Binder is
        // not visible to a normal application.
        val sensorClass = try {
            Class.forName("com.ecarx.xui.adaptapi.car.sensor.CarSensor")
        } catch (error: Throwable) {
            probes += "CarSensor类=" + rootCause(error)
            null
        }
        if (sensorClass != null) {
            val createSensor = allMethods(sensorClass).firstOrNull {
                it.name == "create" && Modifier.isStatic(it.modifiers) &&
                    it.parameterTypes.size == 1 &&
                    Context::class.java.isAssignableFrom(it.parameterTypes[0])
            }
            if (createSensor == null) {
                probes += "CarSensor.create(Context)=未找到"
            } else {
                probe("CarSensor.create(Context)") {
                    invoke(createSensor, null, app)
                }
            }
        }

        val visibleServices = runCatching { listRelatedServices() }
            .getOrElse { "枚举失败：" + rootCause(it) }
        probes += "ServiceManager可见ECARX服务=" + visibleServices

        val unique = all.distinctBy { System.identityHashCode(it) }
        val available = unique.flatMap { target ->
            allMethods(target.javaClass)
                .filter {
                    it.name.contains("Gear", true) ||
                        it.name.contains("Door", true) ||
                        it.name.contains("Property", true) ||
                        it.name.contains("Signal", true) ||
                        it.name.contains("Callback", true) ||
                        it.name.contains("Listener", true) ||
                        it.name.contains("Register", true)
                }
                .map {
                    target.javaClass.name + "." + it.name + "(" +
                        it.parameterTypes.joinToString { p -> p.simpleName } + ")"
                }
        }.distinct()

        lastDiagnostic = buildString {
            append("ECARX入口探测：")
            append(probes.joinToString("；"))
            append("；实例：")
            append(if (unique.isEmpty()) "无" else unique.joinToString { it.javaClass.name })
            append("；相关方法：")
            append(if (available.isEmpty()) "未发现挡位/车门/属性接口" else available.joinToString())
        }

        if (unique.none { hasNoArgGetter(it, "getGearLvrIndcn") } ||
            unique.none { hasNoArgGetter(it, "getDoorDrvrSts") }
        ) {
            throw IllegalStateException(lastDiagnostic + "；未找到灵视所用的无参数挡位/主驾车门getter")
        }
        return unique
    }

    private fun rootCause(error: Throwable): String {
        var current = error
        val seen = HashSet<Throwable>()
        while (current.cause != null && seen.add(current)) current = current.cause!!
        return current.javaClass.simpleName + ": " + (current.message ?: "无详细信息")
    }

    private fun listRelatedServices(): String {
        val managerClass = Class.forName("android.os.ServiceManager")
        val method = allMethods(managerClass).firstOrNull {
            it.name == "listServices" && Modifier.isStatic(it.modifiers) &&
                it.parameterTypes.isEmpty()
        } ?: return "listServices不可用"
        val values = invoke(method, null) as? Array<*> ?: return "listServices返回空"
        val related = values.filterIsInstance<String>().filter {
            it.contains("ecarx", true) || it.contains("car_signal", true)
        }
        return if (related.isEmpty()) "未列出ECARX服务" else related.joinToString()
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
