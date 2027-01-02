/*
 * Copyright (C) 2026 piko <https://github.com/crimera/piko>
 *
 * See the included NOTICE file for GPLv3 §7(b) terms that apply to this code.
 */

package app.crimera.patches.newx.misc.profilecapture

import app.crimera.patches.common.requireExactlyOne
import app.crimera.patches.newx.misc.extension.newXExtensionPatch
import app.crimera.patches.newx.models.fieldForToStringName
import app.crimera.patches.newx.models.requireBridge
import app.crimera.patches.newx.models.toStringModelFingerprint
import app.crimera.patches.newx.settings.Categories
import app.crimera.patches.newx.settings.newXCustomScreen
import app.crimera.patches.newx.settings.resolveNewXIconField
import app.crimera.patches.newx.utils.Constants.COMPATIBILITY_NEW_X
import app.crimera.patches.newx.utils.Constants.EXTENSION_PACKAGE
import app.crimera.patches.newx.utils.unsupportedOnMount
import app.crimera.patches.settings.settingStrings
import app.morphe.patcher.Fingerprint
import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.extensions.InstructionExtensions.addInstructionsWithLabels
import app.morphe.patcher.extensions.InstructionExtensions.getInstruction
import app.morphe.patcher.extensions.InstructionExtensions.instructions
import app.morphe.patcher.patch.PatchException
import app.morphe.patcher.patch.mutableClassDefBy
import app.morphe.patcher.patch.patch
import app.morphe.patcher.patch.resourceXml
import app.morphe.patcher.string
import app.morphe.patcher.util.getReference
import app.morphe.patcher.util.proxy.mutableTypes.MutableClass
import app.morphe.patcher.util.proxy.mutableTypes.MutableMethod
import app.morphe.patcher.util.smali.ExternalLabel
import app.morphe.util.cloneMutable
import com.android.tools.smali.dexlib2.AccessFlags
import com.android.tools.smali.dexlib2.Opcode
import com.android.tools.smali.dexlib2.iface.instruction.OneRegisterInstruction
import com.android.tools.smali.dexlib2.iface.instruction.TwoRegisterInstruction
import com.android.tools.smali.dexlib2.iface.reference.FieldReference
import com.android.tools.smali.dexlib2.iface.reference.StringReference

private const val CAPTURE_PACKAGE = "$EXTENSION_PACKAGE/profilecapture"
private const val API_DESCRIPTOR = "$CAPTURE_PACKAGE/XApi;"
private const val BUTTON_DESCRIPTOR = "$CAPTURE_PACKAGE/ProfileButton;"
private const val FRAGMENT_DESCRIPTOR = "$CAPTURE_PACKAGE/ProfileCaptureFragment;"
private const val CAPTURE_CLASS_PACKAGE = "app.morphe.extension.newx.profilecapture"

private const val OBJECT_DESCRIPTOR = "Ljava/lang/Object;"
private const val STRING_DESCRIPTOR = "Ljava/lang/String;"
private const val ITERABLE_DESCRIPTOR = "Ljava/lang/Iterable;"
private const val IMMUTABLE_SCOPE = "Lkotlinx/collections/immutable/"

/** Timeline queries of a profile, and the search. The names are sent to X, so they stay readable. */
private val REQUIRED_QUERIES =
    listOf(
        "UserProfileOriginalsTimelineQuery",
        "UserProfileNewRepliesTimelineQuery",
        "UserProfileRepostsTimelineQuery",
        "UserProfileMediaTimelineQuery",
        "SearchTimelineQuery",
    )

/**
 * Used if X rejects one of the queries above, and to look for posts the lists above leave out.
 * The capture works without them.
 */
private val OPTIONAL_QUERIES =
    listOf(
        "UserWithProfileTweetsQueryV2",
        "UserProfileRepliesTimelineQuery",
        "UserProfilePhotosTimelineQuery",
        "UserProfileVideosTimelineQuery",
        "GetPostsByIds",
    )

private val QUERY_ID = Regex("[A-Za-z0-9_-]{22}")

private object NewCallFingerprint : Fingerprint(
    definingClass = "Lokhttp3/OkHttpClient;",
    name = "newCall",
    parameters = listOf("Lokhttp3/Request;"),
    returnType = "Lokhttp3/Call;",
)

/** Every answer of the app passes here, whichever way it was asked for. */
private object ResponseFingerprint : Fingerprint(
    definingClass = "Lokhttp3/internal/connection/RealCall;",
    name = "getResponseWithInterceptorChain\$okhttp",
    parameters = emptyList(),
    returnType = "Lokhttp3/Response;",
)

private val profileCaptureManifestPatch =
    patch(
        description = "Adds the service, viewer and log of Profile capture to the Android manifest.",
    ) {
        finalize {
            resourceXml("AndroidManifest.xml").use { manifest ->
                val application = manifest.elements("application").first()
                val packageName = manifest.root.attribute("package").orEmpty()

                application.appendChild("service") {
                    setAttribute("android:name", "$CAPTURE_CLASS_PACKAGE.CaptureService")
                    setAttribute("android:exported", "false")
                    setAttribute("android:foregroundServiceType", "specialUse")
                    appendChild("property") {
                        setAttribute("android:name", "android.app.PROPERTY_SPECIAL_USE_FGS_SUBTYPE")
                        setAttribute("android:value", "Saves a profile for offline use when the user asks for it")
                    }
                }
                application.appendChild("activity") {
                    setAttribute("android:name", "$CAPTURE_CLASS_PACKAGE.CaptureViewerActivity")
                    setAttribute("android:exported", "false")
                    setAttribute("android:theme", "@android:style/Theme.DeviceDefault.NoActionBar")
                    setAttribute("android:configChanges", "orientation|screenSize|smallestScreenSize|screenLayout|keyboardHidden|uiMode")
                }
                application.appendChild("provider") {
                    setAttribute("android:name", "$CAPTURE_CLASS_PACKAGE.CaptureStartupProvider")
                    setAttribute("android:authorities", "$packageName.piko.profilecapture")
                    setAttribute("android:exported", "false")
                    // Before the providers of X, so their crashes are recorded too.
                    setAttribute("android:initOrder", "2000000000")
                }
                manifest.root.appendChild("uses-permission") {
                    setAttribute("android:name", "android.permission.FOREGROUND_SERVICE_SPECIAL_USE")
                }
            }
        }
    }

@Suppress("unused")
val profileCapturePatch =
    patch(
        name = "NewX: Profile capture",
        description = "Adds a download button to profiles that saves the whole profile as an offline page, with all " +
            "posts, images and videos. Settings are in Piko settings → Posts and media → Profile capture.",
        default = true,
    ) {
        unsupportedOnMount()
        compatibleWith(COMPATIBILITY_NEW_X)
        category("NewX patches")
        dependsOn(newXExtensionPatch, profileCaptureManifestPatch)

        newXCustomScreen(
            id = "newx.post_actions_media.profile_capture",
            category = Categories.POST_ACTIONS_MEDIA,
            strings = settingStrings("piko_newx_profile_capture_title", summary = "piko_newx_profile_capture_summary"),
            order = 260,
            fragmentClassDescriptor = FRAGMENT_DESCRIPTOR,
            iconResourceName = "ic_vector_arrow_down_circle_stroke",
        )

        execute {
            hookNetwork()
            addProfileButton()
        }
    }

/** Hands the requests and answers of the app to the extension, and tells it the IDs of the queries it needs. */
private fun hookNetwork() {
    requireExactlyOne("NewX OkHttpClient.newCall", NewCallFingerprint.matchAllOrNull().orEmpty()) { it.method.toString() }
        .method.addInstructions(
            0,
            "invoke-static { p0, p1 }, $API_DESCRIPTOR->onNewCall(Lokhttp3/OkHttpClient;Lokhttp3/Request;)V",
        )

    // The capture stops when X limits the app itself. It only knows about its own limits without this.
    ResponseFingerprint.matchAllOrNull().orEmpty().singleOrNull()?.method?.apply {
        instructions
            .mapIndexedNotNull { index, instruction -> index.takeIf { instruction.opcode == Opcode.RETURN_OBJECT } }
            .asReversed()
            .forEach { index ->
                val register = getInstruction<OneRegisterInstruction>(index).registerA
                addInstructions(
                    index,
                    "invoke-static/range { v$register .. v$register }, $API_DESCRIPTOR->onResponse(Lokhttp3/Response;)V",
                )
            }
    }

    val table =
        REQUIRED_QUERIES.map { it to (queryId(it) ?: throw PatchException("NewX query $it was not found")) } +
            OPTIONAL_QUERIES.mapNotNull { name -> queryId(name)?.let { name to it } }
    mutableClassDefBy(API_DESCRIPTOR).replaceBody(
        "operationTable", "", STRING_DESCRIPTOR,
        """
            const-string v0, "${table.joinToString(";") { (name, id) -> "$name=$id" }}"
            return-object v0
        """,
    )
}

/** Every query class returns its name from one method and the ID X knows it by from another. */
private fun queryId(queryName: String): String? {
    val matches =
        Fingerprint(
            returnType = STRING_DESCRIPTOR,
            parameters = emptyList(),
            filters = listOf(string(queryName)),
            custom = { method, _ -> method.implementation?.instructions?.count() == 2 },
        ).matchAllOrNull().orEmpty()
    if (matches.isEmpty()) return null
    val match = requireExactlyOne("NewX query $queryName", matches) { it.originalClassDef.type }
    val ids =
        match.originalClassDef.methods
            .filter { it.returnType == STRING_DESCRIPTOR && it.parameterTypes.isEmpty() && it.name != "toString" }
            .mapNotNull { method ->
                val instructions = method.implementation?.instructions?.toList() ?: return@mapNotNull null
                if (instructions.size != 2) return@mapNotNull null
                instructions.first().getReference<StringReference>()?.string?.takeIf(QUERY_ID::matches)
            }
    return requireExactlyOne("NewX ID of query $queryName", ids)
}

/**
 * The header and the menu of a profile are drawn from lists of `ProfileMenuItem`. One item is added
 * to each list, and its click is taken out before the profile handles it.
 */
private fun addProfileButton() {
    fun model(name: String, vararg fields: String) =
        requireExactlyOne(
            "NewX $name model",
            toStringModelFingerprint(name, *fields).matchAllOrNull().orEmpty(),
        ) { it.originalClassDef.type }

    val item = model("ProfileMenuItem", "text", "icon", "clickEvent")
    val itemType = item.originalClassDef.type
    val iconType = item.originalMethod.fieldForToStringName("icon").type
    val eventType = item.originalMethod.fieldForToStringName("clickEvent").type

    val header = model("ProfileHeaderButtonSpec", "additionalSmallActionButtons")
    val menu = model("ProfileMenuItems", "shareItem", "overflowItems")
    val listType = header.originalMethod.fieldForToStringName("additionalSmallActionButtons").type
    if (menu.originalMethod.fieldForToStringName("overflowItems").type != listType) {
        throw PatchException("NewX profile button lists have different types")
    }
    mutableClassDefBy(header.originalClassDef.type).hookListParameter(listType, "headerButtons")
    mutableClassDefBy(menu.originalClassDef.type).hookListParameter(listType, "menuItems")

    val button = mutableClassDefBy(BUTTON_DESCRIPTOR)
    button.replaceBody(
        "eventType", "", "Ljava/lang/Class;",
        """
            const-class v0, $eventType
            return-object v0
        """,
    )

    val constructor =
        requireExactlyOne(
            "NewX ProfileMenuItem constructor",
            item.originalClassDef.methods.filter { method ->
                val types = method.parameterTypes.map(CharSequence::toString)
                method.name == "<init>" && types.take(3) == listOf(STRING_DESCRIPTOR, iconType, eventType) &&
                    (types.size == 4 || types.size == 6 && types[5] == "I")
            },
        )
    // Until 12.53 there were two optional values, and a last number that says which of them are left out.
    // Since 12.54 only the color is left, and it may be missing.
    val last = constructor.parameterTypes.size
    val optional = if (last == 6) "const/4 v5, 0x0\nconst/16 v6, 0x18" else ""
    val icon = resolveNewXIconField(iconType, "ic_vector_incoming_stroke", "profile download")
    button.replaceBody(
        "createItem", "$STRING_DESCRIPTOR$OBJECT_DESCRIPTOR", OBJECT_DESCRIPTOR,
        """
            new-instance v0, $itemType
            move-object v1, p0
            sget-object v2, $icon
            move-object v3, p1
            check-cast v3, $eventType
            const/4 v4, 0x0
            $optional
            invoke-direct/range { v0 .. v$last }, $itemType-><init>(${constructor.parameterTypes.joinToString("")})V
            return-object v0
        """,
        locals = 7,
    )

    val converter =
        requireExactlyOne(
            "NewX profile list converter",
            Fingerprint(
                returnType = listType,
                parameters = listOf(ITERABLE_DESCRIPTOR),
                custom = { method, _ ->
                    AccessFlags.STATIC.isSet(method.accessFlags) && method.definingClass.startsWith(IMMUTABLE_SCOPE)
                },
            ).matchAllOrNull().orEmpty(),
        ) { "${it.originalClassDef.type}->${it.originalMethod.name}" }.originalMethod
    button.replaceBody(
        "toProfileList", ITERABLE_DESCRIPTOR, OBJECT_DESCRIPTOR,
        """
            invoke-static { p0 }, ${converter.definingClass}->${converter.name}($ITERABLE_DESCRIPTOR)$listType
            move-result-object v0
            return-object v0
        """,
    )

    hookClicks(eventType)
}

/** Lets the extension replace a list as it is passed to the constructor that keeps it. */
private fun MutableClass.hookListParameter(listType: String, hook: String) {
    val constructor =
        requireExactlyOne(
            "NewX $type constructor",
            methods.filter { it.name == "<init>" && it.parameterTypes.lastOrNull()?.toString() == listType },
        )
    val register = "p${constructor.parameterTypes.sumOf { if (it.toString() == "J" || it.toString() == "D") 2L else 1L }}"
    constructor.addInstructions(
        0,
        """
            invoke-static/range { $register .. $register }, $BUTTON_DESCRIPTOR->$hook($OBJECT_DESCRIPTOR)$OBJECT_DESCRIPTOR
            move-result-object $register
            check-cast $register, $listType
        """,
    )
}

private fun hookClicks(eventType: String) {
    val userType =
        requireExactlyOne(
            "NewX ProfileUser model",
            toStringModelFingerprint("ProfileUser", "id", "screenName", "isProtected").matchAllOrNull().orEmpty(),
        ) { it.originalClassDef.type }.originalClassDef.type

    val handler =
        requireExactlyOne(
            "NewX profile click handler",
            Fingerprint(
                returnType = "V",
                parameters = listOf(eventType),
                filters = listOf(string("share_profile_via")),
            ).matchAllOrNull().orEmpty(),
        ) { "${it.originalClassDef.type}->${it.originalMethod.name}" }.method

    val userIndex =
        handler.instructions.indexOfFirst {
            it.opcode == Opcode.IGET_OBJECT && it.getReference<FieldReference>()?.type == userType
        }
    if (userIndex < 0) throw PatchException("NewX profile click handler does not read the profile")
    val user = handler.getInstruction<TwoRegisterInstruction>(userIndex).registerA
    // The next instruction overwrites this register, so it is free until then.
    val next = handler.getInstruction(userIndex + 1)
    val free = (next as? TwoRegisterInstruction)?.takeIf { next.opcode == Opcode.IGET_OBJECT }?.registerA
    if (free == null || free == user || free > 15 || user > 15) {
        throw PatchException("NewX profile click handler has no free register")
    }
    handler.addInstructionsWithLabels(
        userIndex + 1,
        """
            move-object/from16 v$free, p1
            invoke-static { v$free, v$user }, $BUTTON_DESCRIPTOR->onEvent($OBJECT_DESCRIPTOR$OBJECT_DESCRIPTOR)Z
            move-result v$free
            if-eqz v$free, :piko_continue
            return-void
        """,
        ExternalLabel("piko_continue", next),
    )
}

/** Gives a placeholder method of the extension its real code. */
private fun MutableClass.replaceBody(
    name: String,
    parameters: String,
    returnType: String,
    smali: String,
    locals: Int = 1,
) {
    val placeholder = requireBridge(name, parameters, returnType)
    val method: MutableMethod = placeholder.cloneMutable(additionalRegisters = locals)
    methods.remove(placeholder)
    methods.add(method)
    val implementation = method.implementation ?: throw PatchException("NewX bridge $name has no code")
    for (index in implementation.instructions.lastIndex downTo 0) implementation.removeInstruction(index)
    method.addInstructions(0, smali)
}
