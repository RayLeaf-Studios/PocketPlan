package com.pocket_plan.j7_003.data.shoppinglist

import com.google.gson.GsonBuilder
import com.google.gson.reflect.TypeToken
import com.pocket_plan.j7_003.data.Checkable
import com.pocket_plan.j7_003.data.shoppinglist.sync.ShoppingSync
import com.pocket_plan.j7_003.system_interaction.handler.storage.StorageHandler
import com.pocket_plan.j7_003.system_interaction.handler.storage.StorageId

/**
 * A simple wrapper for shopping lists to easily manage multiple instances of them.
 */
class ShoppingListWrapper(defaultListName: String = ""): ArrayList<Pair<String, ShoppingList>>(), Checkable {
    private val defaultName = defaultListName

    init {
        StorageHandler.createJsonFile(StorageId.SHOPPING_LISTS)
        accountCompatibility()
        fetchList()
        if (this.size == 0)
            this.add(defaultListName, ShoppingList(this))

        // TODO - this is the compatibility layer for saving
        //  category order remove after a few releases
        this.forEach { (_, list) ->
            runCatching {
                list.normalizeCategoryTags()
                list.forEach {
                    if (it.second[0].amount == null)
                        it.second[0].amount = list.indexOf(it).toString()
                }
            }
        }
        save()
    }

    /**
     * Returns the shopping list with the given name.
     * @param name The name of the searched list
     * @return Returns the requested shopping list
     */
    fun getListByName(name: String): ShoppingList? {
        this.forEach {
            if (it.first == name)
                return it.second
        }
        return null
    }

    /**
     * Returns the name of the given list instance, or null if it is not part of this wrapper.
     */
    fun nameOf(list: ShoppingList): String? = firstOrNull { it.second === list }?.first

    /**
     * Adds a new shopping list with the given name.
     * @param name The name the new will be identified with
     * @return A boolean depending on the success of the addition of the new list
     */
    fun add(name: String): Boolean {
        return if (name.trim() == "") false
        else this.add(name, ShoppingList(this))
    }

    /**
     * Adds a new pair of given name and shopping list to the wrapper.
     * @param name The name the shopping list will be identified with
     * @param list The new list added to the wrapper
     * @return A boolean depending on the success of the addition of the new list
     */
    fun add(name: String, list: ShoppingList): Boolean {
        if (contains(name)) {
            return false
        }

        val success = this.add(Pair(name, list))
        save()
        return success
    }

    /**
     * Removes the identifying pair described by the given name from the wrapper.
     * @param name The string the list is identified with
     * @return A boolean depending on the success of the removal
     */
    fun remove(name: String): Boolean {
        var toDelete: Pair<String, ShoppingList>? = null
        this.forEach {
            if (it.first == name)
                toDelete = it
        }

        val success = this.remove(toDelete)
        if (success) ShoppingSync.onListRemoved(this, name)
        save()

        return success
    }

    fun rename(oldName: String, newName: String): Boolean {
        var index = -1
        var list = ShoppingList()

        this.forEach {
            if (it.first == oldName) {
                index = indexOf(it)
                list = it.second
                return@forEach
            }
        }
        if (index == -1)
            return false

        this[index] = this[index].copy(newName, list)
        ShoppingSync.onListRenamed(this, oldName, newName)
        save()
        return true
    }

    /**
     * Checks if the wrapper contains a list with the given name.
     * @param name The name the searched list is supposed to be identified with
     * @return True if a list with the given name is found, false otherwise
     */
    fun contains(name: String): Boolean {
        this.forEach {
        if (it.first.equals(name.trim(), ignoreCase = true))
                return true
        }
        return false
    }

    fun save() {
        StorageHandler.saveAsJsonToFile(
            StorageHandler.files[StorageId.SHOPPING_LISTS],
            this
        )
    }

    private fun fetchList() {
        if (this.isNotEmpty()) return

        val jsonString = StorageHandler.readJsonFromFile(
            StorageHandler.files[StorageId.SHOPPING_LISTS],
            fallbackText = "[]"
        )
        val list: ArrayList<Pair<String, ShoppingList>> = runCatching {
            GsonBuilder().create().fromJson<ArrayList<Pair<String, ShoppingList>>>(
                jsonString,
                object : TypeToken<ArrayList<Pair<String, ShoppingList>>>() {}.type
            )
        }.getOrNull() ?: arrayListOf()
        list.forEach {
            runCatching {
                val name = it.first.trim()
                if (name.isNotEmpty()) {
                    it.second.setWrapper(this)
                    this.add(Pair(name, it.second))
                }
            }
        }
    }

    private fun accountCompatibility() {    // TODO - remove when enough users updated
        StorageHandler.createJsonFile(StorageId.SHOPPING)
        val jsonString = StorageHandler.readJsonFromFile(
            StorageHandler.files[StorageId.SHOPPING],
            fallbackText = "[]"
        )

        if (jsonString == "[]") {
            StorageHandler.files[StorageId.SHOPPING]?.delete()
            StorageHandler.files.remove(StorageId.SHOPPING)
            return
        }

        val list: ArrayList<Pair<String, ArrayList<ShoppingItem>>> = runCatching {
            GsonBuilder().create().fromJson<ArrayList<Pair<String, ArrayList<ShoppingItem>>>>(
                jsonString,
                object : TypeToken<ArrayList<Pair<String, ArrayList<ShoppingItem>>>>() {}.type
            )
        }.getOrNull() ?: arrayListOf()

        val shoppingList = ShoppingList(this)
        list.forEach {
            runCatching {
                shoppingList.add(it)
            }
        }

        this.add(defaultName, shoppingList)
        StorageHandler.files[StorageId.SHOPPING]?.delete()
        StorageHandler.files.remove(StorageId.SHOPPING)
    }

    override fun check() {
        this.forEach {
            if (it.first == null || it.second == null) {
                throw java.lang.NullPointerException()
            }
        }
    }
}
