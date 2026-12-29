package com.zerobounce.android

import com.google.gson.annotations.JsonAdapter
import com.google.gson.annotations.SerializedName

/**
 * The model used for the GET /activity request.
 *
 * @property activeInDays the day count, null for none. The API caps it and answers `"365+"`,
 * which is 365 here.
 * @property activeInDaysText the day count as the API sent it, such as `"180"` or `"365+"`;
 * null for none.
 */
@JsonAdapter(StrictTypes.ActivityDays::class)
data class ZBActivityDataResponse(

    val found: Boolean = false,

    @SerializedName("active_in_days")
    val activeInDays: Int? = null,

    @Transient
    val activeInDaysText: String? = activeInDays?.toString()
) : JSONConvertable