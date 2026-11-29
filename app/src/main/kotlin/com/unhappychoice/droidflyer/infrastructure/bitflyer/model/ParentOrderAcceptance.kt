package com.unhappychoice.droidflyer.infrastructure.bitflyer.model

import com.google.gson.JsonDeserializationContext
import com.google.gson.JsonDeserializer
import com.google.gson.JsonElement
import com.google.gson.annotations.JsonAdapter
import java.lang.reflect.Type

@JsonAdapter(ParentOrderAcceptance.Deserializer::class, nullSafe = false)
data class ParentOrderAcceptance(val parentOrderAcceptanceId: String) {
    init {
        require(parentOrderAcceptanceId.isNotBlank()) { "Order acceptance ID must not be blank" }
    }

    internal class Deserializer : JsonDeserializer<ParentOrderAcceptance> {
        override fun deserialize(
            json: JsonElement,
            type: Type,
            context: JsonDeserializationContext
        ): ParentOrderAcceptance =
            ParentOrderAcceptance(json.requireAcceptanceId("parent_order_acceptance_id"))
    }
}
