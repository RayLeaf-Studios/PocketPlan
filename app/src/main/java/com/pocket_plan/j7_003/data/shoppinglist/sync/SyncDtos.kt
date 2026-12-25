package com.pocket_plan.j7_003.data.shoppinglist.sync

/*
 * The JSON bodies of PocketSync's API v2 (SYNC_PROTOCOL.md, section 4). They are parsed with Gson,
 * which does not respect Kotlin's nullability, so every property is nullable here and is checked when
 * it is mapped to the model ([toModel] throws an [IllegalArgumentException] for malformed data).
 */

data class HlcDto(
    val physicalTime: Long?,
    val logicalCounter: Int?,
    val nodeId: String?,
)

data class StringFieldDto(val value: String?, val hlc: HlcDto?)

data class BooleanFieldDto(val value: Boolean?, val hlc: HlcDto?)

data class StringListFieldDto(val value: List<String?>?, val hlc: HlcDto?)

data class ShoppingItemDto(
    val id: String?,
    val name: StringFieldDto?,
    val category: StringFieldDto?,
    val suggestedUnit: StringFieldDto?,
    val amount: StringFieldDto?,
    val unit: StringFieldDto?,
    val checked: BooleanFieldDto?,
    val deleted: BooleanFieldDto?,
)

/** Body of `PUT /api/v2/lists/{id}`. */
data class NewShoppingListDto(
    val name: StringFieldDto,
    val categoryOrder: StringListFieldDto?,
    val items: List<ShoppingItemDto>,
)

/** Body of `POST /api/v2/lists/{id}/sync`. */
data class SyncRequestDto(
    val since: Long?,
    val name: StringFieldDto?,
    val categoryOrder: StringListFieldDto?,
    val items: List<ShoppingItemDto>,
)

/** Answer of `PUT` and `sync`. */
data class SyncResponseDto(
    val cursor: Long?,
    val serverTime: Long?,
    val name: StringFieldDto?,
    val categoryOrder: StringListFieldDto?,
    val items: List<ShoppingItemDto?>?,
)

/** Body of a failed request. */
data class ErrorDto(
    val error: String?,
    val message: String?,
    val serverTime: Long?,
)

/** A [SyncResponseDto] that was checked and mapped to the model. */
class SyncResponse(
    val cursor: Long,
    val serverTime: Long,
    val name: SyncField<String>,
    val categoryOrder: SyncField<List<String>>?,
    val items: List<SyncItem>,
) {
    fun allTimestamps(): Sequence<Hlc> =
        sequenceOf(name.hlc) + listOfNotNull(categoryOrder?.hlc).asSequence() +
            items.asSequence().flatMap { it.timestamps() }
}

fun Hlc.toDto() = HlcDto(physicalTime, logicalCounter, nodeId)

fun SyncField<String>.toDto() = StringFieldDto(value, hlc.toDto())

@JvmName("nullableStringToDto")
fun SyncField<String?>.toDto() = StringFieldDto(value, hlc.toDto())

@JvmName("booleanToDto")
fun SyncField<Boolean>.toDto() = BooleanFieldDto(value, hlc.toDto())

@JvmName("stringListToDto")
fun SyncField<List<String>>.toDto() = StringListFieldDto(value, hlc.toDto())

fun SyncItem.toDto() = ShoppingItemDto(
    id = id,
    name = name.toDto(),
    category = category.toDto(),
    suggestedUnit = suggestedUnit.toDto(),
    amount = amount.toDto(),
    unit = unit.toDto(),
    checked = checked.toDto(),
    deleted = deleted.toDto(),
)

fun HlcDto?.toModel(): Hlc {
    requireNotNull(this) { "Missing timestamp" }
    val physicalTime = requireNotNull(physicalTime) { "Missing physicalTime" }
    val logicalCounter = requireNotNull(logicalCounter) { "Missing logicalCounter" }
    val nodeId = requireNotNull(nodeId) { "Missing nodeId" }
    require(nodeId.isNotEmpty()) { "Empty nodeId" }
    return Hlc(physicalTime, logicalCounter, nodeId)
}

fun StringFieldDto?.toRequiredModel(): SyncField<String> {
    requireNotNull(this) { "Missing field" }
    return SyncField(requireNotNull(value) { "Missing value" }, hlc.toModel())
}

fun StringFieldDto?.toOptionalModel(): SyncField<String?> {
    requireNotNull(this) { "Missing field" }
    return SyncField(value, hlc.toModel())
}

fun BooleanFieldDto?.toModel(): SyncField<Boolean> {
    requireNotNull(this) { "Missing field" }
    return SyncField(requireNotNull(value) { "Missing value" }, hlc.toModel())
}

fun StringListFieldDto.toModel(): SyncField<List<String>> {
    val codes = requireNotNull(value) { "Missing value" }.map { requireNotNull(it) { "Missing code" } }
    return SyncField(codes, hlc.toModel())
}

fun ShoppingItemDto?.toModel(): SyncItem {
    requireNotNull(this) { "Missing item" }
    val id = requireNotNull(id) { "Missing item id" }
    val category = category.toRequiredModel()
    require(category.value.isNotBlank()) { "Blank category of item $id" }

    return SyncItem(
        id = id,
        name = name.toRequiredModel(),
        category = category,
        suggestedUnit = suggestedUnit.toOptionalModel(),
        amount = amount.toOptionalModel(),
        unit = unit.toOptionalModel(),
        checked = checked.toModel(),
        deleted = deleted.toModel(),
    )
}

fun SyncResponseDto.toModel() = SyncResponse(
    cursor = requireNotNull(cursor) { "Missing cursor" },
    serverTime = requireNotNull(serverTime) { "Missing serverTime" },
    name = name.toRequiredModel(),
    categoryOrder = categoryOrder?.toModel(),
    items = items.orEmpty().map { it.toModel() },
)

data class ShareCodeDto(val code: String?, val expiresAt: Long?)

data class SharedListDto(val listId: String?)

fun ShareCodeDto.toModel(): ShareCode {
    val code = requireNotNull(code) { "Missing code" }
    require(JoinTarget.isShareCode(code)) { "Malformed code" }
    return ShareCode(code, requireNotNull(expiresAt) { "Missing expiresAt" })
}

/** The id of the list. */
fun SharedListDto.toModel(): String {
    val listId = requireNotNull(listId) { "Missing listId" }
    require(JoinTarget.isListId(listId)) { "Malformed listId" }
    return listId
}
