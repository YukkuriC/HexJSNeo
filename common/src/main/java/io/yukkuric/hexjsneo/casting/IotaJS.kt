package io.yukkuric.hexjsneo.casting

import at.petrak.hexcasting.api.casting.eval.*
import at.petrak.hexcasting.api.casting.eval.sideeffects.OperatorSideEffect.DoMishap
import at.petrak.hexcasting.api.casting.eval.vm.*
import at.petrak.hexcasting.api.casting.iota.Iota
import at.petrak.hexcasting.api.casting.iota.IotaType
import at.petrak.hexcasting.api.casting.math.HexDir
import at.petrak.hexcasting.api.casting.math.HexPattern
import at.petrak.hexcasting.api.casting.mishaps.Mishap
import at.petrak.hexcasting.common.lib.hex.HexEvalSounds
import at.petrak.hexcasting.xplat.IXplatAbstractions
import com.google.common.base.Supplier
import dev.latvian.mods.kubejs.typings.Info
import dev.latvian.mods.rhino.util.HideFromJS
import io.yukkuric.hexjsneo.ext.*
import net.minecraft.ChatFormatting
import net.minecraft.nbt.CompoundTag
import net.minecraft.network.RegistryFriendlyByteBuf
import net.minecraft.network.chat.*
import net.minecraft.network.codec.ByteBufCodecs
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.level.ServerLevel

class IotaJS(val data: CompoundTag, private val typeJSRaw: Type) : Iota(typeJSRaw) {
    companion object {
        @JvmStatic
        @Info("create an iota type holding all custom logics")
        fun type(id: ResourceLocation) = Type(id)

        val HOLDER = HashMap<ResourceLocation, Type>()

        @HideFromJS
        fun register(regFunc: (ResourceLocation, IotaType<*>) -> Any?) {
            for ((key, value) in HOLDER.entries) {
                val box = BoxedIotaType(value)
                value.box = box
                regFunc(key, box)
            }
        }

        @HideFromJS
        class BoxedIotaType(override var inner: Type) : IotaType<IotaJS>(),
            BoxedRegistry<Type, IotaType<IotaJS>, BoxedIotaType> {
            override fun codec() = inner.codec()
            override fun streamCodec() = inner.streamCodec()
            override fun color() = inner.color()
            override fun validate(iota: IotaJS, level: ServerLevel) = inner.validate(iota, level)
            override fun usesListCommas() = inner.usesListCommas()

            override fun equals(other: Any?): Boolean {
                if (other is Type) return this.inner == other
                return super.equals(other)
            }
        }

        // iota dummy
        val DUMMY_TRUTHY = { _: IotaJS, _: CastingEnvironment? -> true }
        val DUMMY_TOLERATE = tolerate@{ self: IotaJS, other: Iota ->
            if (!typesMatch(self, other) || other !is IotaJS) return@tolerate false
            self.data == other.data
        }
        val DUMMY_DISPLAY = { self: IotaJS -> Component.literal("[${self.typeJS.id} ${self.data}]") }
        val DUMMY_HASHCODE = { self: IotaJS -> self.data.hashCode() }
        val DUMMY_SIZE_DEPTH = { _: IotaJS -> 1 }

        // iota type dummy
        val DUMMY_VALIDATE = { _: IotaJS, _: ServerLevel -> true }
        val DUMMY_COLOR = { 0xff00ffff.toDouble() } // no int/long in JS
        val DUMMY_COMMA = { true }

        private val STUB_PATTERN_FOR_MISHAP = HexPattern.fromAngleString("", HexDir.WEST, false)
    }

    internal val typeJS get() = typeJSRaw.box?.inner ?: typeJSRaw

    override fun isTruthy(env: CastingEnvironment?) = typeJS.handlerTruthy(this, env)
    override fun toleratesOther(other: Iota) = typeJS.handlerTolerate(this, other)
    override fun display(): Component {
        try {
            return typeJS.handlerDisplay(this)
        } catch (e: Throwable) {
            val trace = e.stackTraceToString()
            return Component.literal("[${e.javaClass.simpleName}: ${e.message}]").withStyle(ChatFormatting.DARK_RED)
                .withStyle(
                    Style.EMPTY
                        .withClickEvent(ClickEvent(ClickEvent.Action.COPY_TO_CLIPBOARD, trace))
                        .withHoverEvent(
                            HoverEvent(
                                HoverEvent.Action.SHOW_TEXT,
                                Component.translatable("chat.copy.click")
                            )
                        )
                )
        }
    }

    override fun hashCode() = typeJS.handlerHashCode(this)
    override fun size() = typeJS.handlerSize(this)
    override fun depth() = typeJS.handlerDepth(this)

    @get:Info("a slot to store temporary calculated objects; not guaranteed how long it lasts")
    var cache: Any? = null

    // executable iota
    override fun execute(vm: CastingVM, world: ServerLevel, continuation: SpellContinuation) =
        if (typeJS.customExecute) typeJS.handleExecute(this, vm, world, continuation)
        else super.execute(vm, world, continuation)

    override fun executeInParens(vm: CastingVM, world: ServerLevel, continuation: SpellContinuation) =
        if (typeJS.customExecuteInParens) typeJS.handleExecuteInParens(this, vm, world, continuation)
        else super.executeInParens(vm, world, continuation)

    override fun executable() = typeJS.customExecute || typeJS.customExecuteInParens

    /*
    override fun subIotas() = TODO()
    */

    class IotaAction : ActionJS() {
        lateinit var iota: IotaJS
        val data get() = iota.data
    }

    class Type(override val id: ResourceLocation) : IotaType<IotaJS>(), BoxedContent, PipeSelf<Type>,
        Supplier<IotaType<out Iota?>?> {
        var box: BoxedIotaType? = null
        override fun get() = box ?: this
        override fun equals(other: Any?): Boolean {
            if (other is BoxedIotaType) return other.inner == this
            return super.equals(other)
        }

        //#region executable iota
        private var delegateAction = IotaAction()
        var customExecute = false
        var customExecuteInParens = false

        internal fun handleExecute(
            self: IotaJS, vm: CastingVM, world: ServerLevel, continuation: SpellContinuation
        ): CastResult {
            return try {
                delegateAction.iota = self
                val resolvedType = ResolvedPatternType.EVALUATED
                val mid = delegateAction.operate(vm.env, vm.image, continuation)
                CastResult(self, mid.newContinuation, mid.newImage, mid.sideEffects, resolvedType, mid.sound)
            } catch (mishap: Mishap) {
                generalExecuteFail(mishap, self, vm, continuation)
            }
        }

        internal fun handleExecuteInParens(
            self: IotaJS, vm: CastingVM, world: ServerLevel, continuation: SpellContinuation
        ): CastResult {
            return try {
                delegateAction.iota = self
                val mid = delegateAction.operateInParens(vm.env, vm.image, continuation, self)
                CastResult(self, mid.newContinuation, mid.newImage, mid.sideEffects, mid.resolutionType, mid.sound)
            } catch (mishap: Mishap) {
                generalExecuteFail(mishap, self, vm, continuation)
            }
        }

        private fun generalExecuteFail(
            mishap: Mishap, self: IotaJS, vm: CastingVM, continuation: SpellContinuation
        ): CastResult {
            // from https://github.com/FallingColors/HexMod/blob/main/Common/src/main/java/at/petrak/hexcasting/api/casting/iota/PatternIota.java
            val wipeParens =
                ((continuation as? SpellContinuation.NotDone)?.frame as? FrameEvaluate)?.isMetacasting ?: false
            return CastResult(
                self,
                continuation,
                if (wipeParens) vm.image.withResetEscape() else null,
                listOf(DoMishap(mishap, Mishap.Context(STUB_PATTERN_FOR_MISHAP, null))),
                mishap.resolutionType(vm.env),
                HexEvalSounds.MISHAP.get()
            )
        }
        //#endregion

        // iota handlers
        var handlerTruthy = DUMMY_TRUTHY
        var handlerTolerate = DUMMY_TOLERATE
        var handlerDisplay: (IotaJS) -> Component = DUMMY_DISPLAY
        var handlerHashCode = DUMMY_HASHCODE
        var handlerSize = DUMMY_SIZE_DEPTH
        var handlerDepth = DUMMY_SIZE_DEPTH
        // type handlers
        var handlerColor = DUMMY_COLOR
        var handlerValidate = DUMMY_VALIDATE
        var handlerListCommas = DUMMY_COMMA

        //#region registry & codec
        init {
            HOLDER[id] = this
            hotSwap(IXplatAbstractions.INSTANCE?.iotaTypeRegistry) {
                box = it as BoxedIotaType
            }
        }

        private val _consumer = { data: CompoundTag -> IotaJS(data, this) }
        private val _codec = CompoundTag.CODEC.xmap(_consumer, IotaJS::data).fieldOf("data")
        private val _streamCodec =
            ByteBufCodecs.COMPOUND_TAG.map(_consumer, IotaJS::data).mapStream({ b: RegistryFriendlyByteBuf -> b })

        override fun codec() = _codec
        override fun streamCodec() = _streamCodec
        //#endregion

        override fun color() = (handlerColor().toLong() and 0xFFFFFFFFL).toInt() // no int/long in JS
        override fun validate(iota: IotaJS, level: ServerLevel) = handlerValidate(iota, level)
        override fun usesListCommas() = handlerListCommas()

        @Info("KJS-ish operate method setter, accepting whether to use custom execution outside and inside parens, and a callback accepting inner `ActionJS`")
        fun setOperate(
            isCustomOperate: Boolean,
            isCustomOperateInParens: Boolean,
            methodsSetter: (action: IotaAction) -> Unit
        ) = also {
            customExecute = isCustomOperate
            customExecuteInParens = isCustomOperateInParens
            methodsSetter(delegateAction)
        }

        //#region KJS interface simple
        fun setTruthy(handler: (IotaJS, CastingEnvironment?) -> Boolean) = also { handlerTruthy = handler }
        fun setConstTruthy(value: Boolean) = also { handlerTruthy = { _, _ -> value } }

        fun setTolerate(handler: (IotaJS, Iota) -> Boolean) = also { handlerTolerate = handler }

        fun setDisplay(handler: (IotaJS) -> Component) = also { handlerDisplay = handler }
        fun setConstDisplay(value: Component) = also { handlerDisplay = { value } }

        fun setHashCode(handler: (IotaJS) -> Int) = also { handlerHashCode = handler }
        fun setConstHashCode(value: Int) = also { handlerHashCode = { value } }

        fun setSize(handler: (IotaJS) -> Int) = also { handlerSize = handler }
        fun setConstSize(value: Int) = also { handlerSize = { value } }

        fun setDepth(handler: (IotaJS) -> Int) = also { handlerDepth = handler }
        fun setConstDepth(value: Int) = also { handlerDepth = { value } }

        fun setColor(handler: () -> Double) = also { handlerColor = handler }
        fun setConstColor(value: Double) = also { handlerColor = { value } }

        fun setValidate(handler: (IotaJS, ServerLevel) -> Boolean) = also { handlerValidate = handler }
        fun setConstValidate(value: Boolean) = also { handlerValidate = { _, _ -> value } }

        fun setListCommas(handler: () -> Boolean) = also { handlerListCommas = handler }
        fun setConstListCommas(value: Boolean) = also { handlerListCommas = { value } }
        //#endregion
    }
}