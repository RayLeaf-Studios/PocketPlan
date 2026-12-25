package com.pocket_plan.j7_003.data.shoppinglist

import com.google.gson.annotations.SerializedName

data class ShoppingItem(
    @SerializedName(value = "n")
    var name: String?,

    @SerializedName(value = "t")
    var tag: String,

    @SerializedName(value = "s")
    var suggestedUnit: String?,

    @SerializedName(value = "a")
    var amount: String?,

    @SerializedName(value = "u")
    var unit: String?,

    @SerializedName(value = "c")
    var checked: Boolean,

    /**
     * The id the item is synced with. `null` for markers and for items of lists that were never
     * shared (old save files do not have it either).
     */
    @SerializedName(value = "i")
    var id: String? = null)
{
    constructor(tag: String, checked: Boolean, position: String?): this(null, tag, null, position, null, checked)
}
