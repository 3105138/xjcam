package com.xjcam.car

import android.content.Context
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Modifier

/**
 * Optional Android Automotive bridge. It deliberately fails closed: automatic recording
 * is not started unless both gear and driver-door values can be read successfully.
 *
 * GEAR_SELECTION: 289408000, GEAR_PARK: 4.
 * DOOR_POS: 373295872, driver/front-left door area: 1; zero means closed.
 */
internal class VehicleSignalReader(context: Context) {
    private val car: Any
    private val propertyManager: Any

    init {
        val carClass = Class.forName("android.car.Car")
        val factory = carClass.methods.firstOrNull {
            it.name == "createCar" &&
                Modifier.isStatic(it.modifiers) &&
                it.parameterTypes.size == 1 &&
                Context::class.java.isAssignableFrom(it.parameterTypes[0])
        } ?: throw IllegalStateException("车机未提供 android.car.Car.createCar(Context)")

        car = invokeSafely { factory.invoke(null, context.applicationContext) }
            ?: throw IllegalStateException("无法连接车机 Car Service")

        val managerFactory = car.javaClass.methods.firstOrNull {
            it.name == "getCarManager" &&
                it.parameterTypes.size == 1 &&
                it.parameterTypes[0] == String::class.java
        } ?: throw IllegalStateException("车机 Car Service 不支持 getCarManager")

        propertyManager = invokeSafely { managerFactory.invoke(car, "property") }
            ?: throw IllegalStateException("车机未开放车辆属性服务")
    }

    fun readState(): VehicleState {
        val gear = readIntProperty(GEAR_SELECTION, GLOBAL_AREA)
        val doorPosition = readIntProperty(DOOR_POS, DRIVER_DOOR_AREA)
        return VehicleState(gearSelection = gear, driverDoorPosition = doorPosition)
    }

    private fun readIntProperty(propertyId: Int, areaId: Int): Int {
        val methods = propertyManager.javaClass.methods

        val direct = methods.firstOrNull {
            it.name == "getIntProperty" &&
                it.parameterTypes.size == 2 &&
                it.parameterTypes.all { type -> type == Int::class.javaPrimitiveType || type == Int::class.javaObjectType }
        }
        if (direct != null) {
            val value = invokeSafely { direct.invoke(propertyManager, propertyId, areaId) }
            return (value as? Number)?.toInt()
                ?: throw IllegalStateException("车辆属性 $propertyId 返回值不是整数")
        }

        val typed = methods.firstOrNull {
            it.name == "getProperty" &&
                it.parameterTypes.size == 3 &&
                it.parameterTypes[0] == Class::class.java
        }
        if (typed != null) {
            val result = invokeSafely {
                typed.invoke(propertyManager, Integer::class.javaObjectType, propertyId, areaId)
            }
            return extractIntegerValue(result, propertyId)
        }

        val untyped = methods.firstOrNull {
            it.name == "getProperty" &&
                it.parameterTypes.size == 2 &&
                it.parameterTypes.all { type -> type == Int::class.javaPrimitiveType || type == Int::class.javaObjectType }
        }
        if (untyped != null) {
            val result = invokeSafely { untyped.invoke(propertyManager, propertyId, areaId) }
            return extractIntegerValue(result, propertyId)
        }

        throw IllegalStateException("车机 CarPropertyManager 不支持读取车辆属性")
    }

    private fun extractIntegerValue(result: Any?, propertyId: Int): Int {
        if (result is Number) return result.toInt()
        if (result == null) throw IllegalStateException("车辆属性 $propertyId 当前不可用")
        val getter = result.javaClass.methods.firstOrNull {
            it.name == "getValue" && it.parameterTypes.isEmpty()
        } ?: throw IllegalStateException("车辆属性 $propertyId 返回格式无法识别")
        val value = invokeSafely { getter.invoke(result) }
        return (value as? Number)?.toInt()
            ?: throw IllegalStateException("车辆属性 $propertyId 当前没有有效数值")
    }

    fun close() {
        runCatching {
            car.javaClass.methods.firstOrNull {
                it.name == "disconnect" && it.parameterTypes.isEmpty()
            }?.invoke(car)
        }
    }

    private fun invokeSafely(block: () -> Any?): Any? {
        try {
            return block()
        } catch (e: InvocationTargetException) {
            throw e.targetException
        }
    }

    data class VehicleState(
        val gearSelection: Int,
        val driverDoorPosition: Int
    )

    companion object {
        const val GEAR_SELECTION = 289408000
        const val GEAR_PARK = 4
        const val DOOR_POS = 373295872
        const val GLOBAL_AREA = 0
        const val DRIVER_DOOR_AREA = 1
    }
}
