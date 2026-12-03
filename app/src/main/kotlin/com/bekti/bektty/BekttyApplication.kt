package com.bekti.bektty

import android.app.Application
import com.bekti.bektty.data.Vault
import com.bekti.bektty.session.Sessions

class BekttyApplication : Application() {
    val vault by lazy { Vault(this) }
    val sessions by lazy { Sessions(this, vault) }
}
