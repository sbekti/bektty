package com.bekti.bektty

import android.app.Application
import com.bekti.bektty.data.Vault

class BekttyApplication : Application() {
    val vault by lazy { Vault(this) }
}
