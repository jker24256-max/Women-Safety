package com.example.safestep

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.location.LocationListener
import android.location.Location
import android.location.LocationManager
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.telephony.PhoneStateListener
import android.telephony.SmsManager
import android.telephony.TelephonyManager
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.functions.FirebaseFunctions
import com.google.firebase.messaging.FirebaseMessaging
import org.json.JSONArray
import java.util.concurrent.Executor

class MainActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private val preferences by lazy {
        getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
    }

    private lateinit var phoneField: EditText
    private lateinit var contactList: LinearLayout
    private lateinit var statusText: TextView
    private lateinit var autoModeText: TextView
    private lateinit var autoModeButton: Button
    private lateinit var nearbySharingText: TextView
    private lateinit var nearbySharingButton: Button
    private lateinit var responderModeText: TextView
    private lateinit var responderModeButton: Button
    private lateinit var stopCallsButton: Button
    private val contacts = mutableListOf<String>()
    private var pendingAlert: AlertType? = null
    private var pendingAutoModeEnable = false
    private var pendingEmergencyLocationPermission = false
    private var pendingResponderEnable = false
    private var isResponderAvailable = false
    private var firebaseApp: FirebaseApp? = null
    private var pendingSince = 0L
    private var callQueue = emptyList<String>()
    private var nextCallIndex = 0
    private var callSequenceActive = false
    private var currentCallWasActive = false
    private val telephonyManager by lazy {
        getSystemService(Context.TELEPHONY_SERVICE) as TelephonyManager
    }
    @Suppress("DEPRECATION")
    private val callStateListener = object : PhoneStateListener() {
        override fun onCallStateChanged(state: Int, phoneNumber: String?) {
            if (!callSequenceActive) return
            if (state != TelephonyManager.CALL_STATE_IDLE) {
                currentCallWasActive = true
                handler.removeCallbacks(callSetupTimeout)
            } else if (currentCallWasActive) {
                currentCallWasActive = false
                handler.removeCallbacks(callSetupTimeout)
                handler.removeCallbacks(advanceCallSequence)
                handler.postDelayed(advanceCallSequence, CALL_END_DELAY_MS)
            }
        }
    }
    private val advanceCallSequence = Runnable { callNextContact() }
    private val responderLocationListener = LocationListener { location ->
        if (isResponderAvailable) updateResponderLocation(location)
    }
    private val dispatchPendingAlert = Runnable {
        pendingAlert?.let(::dispatchAlert)
        pendingAlert = null
    }
    private val callSetupTimeout = Runnable {
        if (callSequenceActive && !currentCallWasActive) {
            statusText.text = "Call did not connect; trying the next saved contact."
            callNextContact()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        configureFirebase()
        window.statusBarColor = Color.rgb(74, 20, 140)
        window.navigationBarColor = Color.WHITE
        window.decorView.systemUiVisibility =
            window.decorView.systemUiVisibility or
                android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        setContentView(createContent())
    }

    override fun onDestroy() {
        stopResponderAvailability(updateServer = true)
        stopCallSequence(null)
        super.onDestroy()
    }

    override fun onStop() {
        stopResponderAvailability(updateServer = true)
        super.onStop()
    }

    @Deprecated("Deprecated in Android")
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            AUTO_MODE_PERMISSION_REQUEST -> {
                if (!pendingAutoModeEnable) return
                pendingAutoModeEnable = false
                if (hasAutomaticAlertPermissions()) {
                    preferences.edit().putBoolean(AUTO_MODE_KEY, true).apply()
                    updateAutoModeUi()
                    statusText.text = "Automatic emergency texts and calls are enabled for saved contacts."
                } else {
                    preferences.edit().putBoolean(AUTO_MODE_KEY, false).apply()
                    updateAutoModeUi()
                    statusText.text = "Automatic alerts need SMS, calling, and phone-state permissions."
                }
            }

            EMERGENCY_LOCATION_PERMISSION_REQUEST -> {
                if (!pendingEmergencyLocationPermission) return
                pendingEmergencyLocationPermission = false
                if (hasLocationPermission()) {
                    statusText.text = "Getting your current location for the emergency alert."
                    requestCurrentLocation { location ->
                        sendAutomaticAlert(AlertType.EMERGENCY, location)
                    }
                } else {
                    statusText.text = "Location permission denied. Sending the emergency alert without a location and starting calls."
                    sendAutomaticAlert(AlertType.EMERGENCY, null)
                }
            }

            RESPONDER_PERMISSION_REQUEST -> {
                if (!pendingResponderEnable) return
                pendingResponderEnable = false
                if (hasLocationPermission() && hasNotificationPermission()) {
                    enableResponderAvailability()
                } else {
                    statusText.text = "Location and notification permissions are needed for nearby responder mode."
                }
            }
        }
    }

    private fun createContent(): ScrollView {
        contacts.clear()
        val savedContacts = preferences.getString(CONTACTS_KEY, null)
        if (savedContacts != null) {
            val savedArray = JSONArray(savedContacts)
            for (index in 0 until savedArray.length()) {
                savedArray.optString(index).takeIf(String::isNotBlank)?.let(contacts::add)
            }
        } else {
            preferences.getString(CONTACT_KEY, null)?.takeIf(String::isNotBlank)?.let(contacts::add)
            saveContacts()
        }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(28), dp(24), dp(24))
            setBackgroundColor(Color.rgb(250, 247, 252))
        }

        content.addView(TextView(this).apply {
            text = "Your safety comes first"
            textSize = 28f
            setTextColor(Color.rgb(49, 27, 74))
            gravity = Gravity.CENTER
        }, fullWidthWrap())

        content.addView(TextView(this).apply {
            text = "Save trusted contacts below. Automatic mode texts all contacts for any alert and calls them in order for an emergency or panic alert."
            textSize = 16f
            setTextColor(Color.rgb(75, 65, 82))
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, dp(20))
        }, fullWidthWrap())

        content.addView(TextView(this).apply {
            text = "TRUSTED CONTACT NUMBERS"
            textSize = 14f
            setTextColor(Color.rgb(74, 20, 140))
            setPadding(0, 0, 0, dp(6))
        }, fullWidthWrap())

        phoneField = EditText(this).apply {
            hint = "Add a phone number"
            inputType = android.text.InputType.TYPE_CLASS_PHONE
            setSingleLine(true)
            contentDescription = "Phone number to add to trusted contacts"
        }
        content.addView(phoneField, fullWidthWrap())
        content.addView(Button(this).apply {
            text = "Add trusted number"
            setOnClickListener { addTrustedNumber() }
        }, fullWidthWrap().apply {
            bottomMargin = dp(8)
        })
        contactList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        content.addView(contactList, fullWidthWrap().apply {
            bottomMargin = dp(18)
        })

        autoModeText = TextView(this).apply {
            text = "Automatic mode is off. Enable it once to allow alert texts and emergency calls without per-alert confirmation."
            textSize = 14f
            setTextColor(Color.rgb(75, 65, 82))
            setPadding(0, dp(8), 0, dp(4))
        }
        content.addView(autoModeText, fullWidthWrap())
        autoModeButton = Button(this).apply {
            setOnClickListener { toggleAutomaticAlerts() }
        }
        content.addView(autoModeButton, fullWidthWrap().apply {
            bottomMargin = dp(18)
        })

        nearbySharingText = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.rgb(75, 65, 82))
            setPadding(0, dp(8), 0, dp(4))
        }
        content.addView(nearbySharingText, fullWidthWrap())
        nearbySharingButton = Button(this).apply {
            setOnClickListener { toggleNearbyEmergencySharing() }
        }
        content.addView(nearbySharingButton, fullWidthWrap().apply {
            bottomMargin = dp(12)
        })

        responderModeText = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.rgb(75, 65, 82))
            setPadding(0, dp(8), 0, dp(4))
        }
        content.addView(responderModeText, fullWidthWrap())
        responderModeButton = Button(this).apply {
            setOnClickListener { toggleResponderAvailability() }
        }
        content.addView(responderModeButton, fullWidthWrap().apply {
            bottomMargin = dp(18)
        })

        content.addView(alertButton(
            "I FEEL UNCOMFORTABLE",
            Color.rgb(123, 31, 162),
            AlertType.UNCOMFORTABLE
        ), buttonLayoutParams())
        content.addView(alertButton(
            "SOMEONE IS FOLLOWING ME",
            Color.rgb(198, 40, 40),
            AlertType.FOLLOWED
        ), buttonLayoutParams())
        content.addView(alertButton(
            "EMERGENCY",
            Color.rgb(136, 14, 79),
            AlertType.EMERGENCY
        ), buttonLayoutParams())
        stopCallsButton = Button(this).apply {
            text = "Stop calling remaining contacts"
            visibility = android.view.View.GONE
            setOnClickListener { stopCallSequence("Remaining emergency calls stopped.") }
        }
        content.addView(stopCallsButton, buttonLayoutParams())

        statusText = TextView(this).apply {
            text = "Location is optional. If allowed, a recent location is added to the draft message."
            textSize = 14f
            setTextColor(Color.rgb(75, 65, 82))
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(12))
            contentDescription = text
        }
        content.addView(statusText, fullWidthWrap())

        content.addView(Button(this).apply {
            text = "Location and permission settings"
            setOnClickListener {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.fromParts("package", packageName, null)
                })
            }
        }, fullWidthWrap())

        renderContactList()
        updateAutoModeUi()
        updateNearbyUi()
        updateResponderUi()
        return ScrollView(this).apply {
            setFillViewport(true)
            addView(content)
        }
    }

    private fun addTrustedNumber() {
        val number = phoneField.text.toString().trim()
        if (number.count(Char::isDigit) < MINIMUM_PHONE_DIGITS) {
            statusText.text = "Enter a valid phone number before adding it."
            phoneField.requestFocus()
            return
        }
        if (contacts.any { it.filter(Char::isDigit) == number.filter(Char::isDigit) }) {
            statusText.text = "That phone number is already in your trusted contacts."
            return
        }

        contacts.add(number)
        saveContacts()
        phoneField.text.clear()
        renderContactList()
        statusText.text = "Trusted number saved on this phone."
    }

    private fun removeTrustedNumber(number: String) {
        contacts.remove(number)
        saveContacts()
        renderContactList()
        statusText.text = "Trusted number removed."
    }

    private fun renderContactList() {
        contactList.removeAllViews()
        if (contacts.isEmpty()) {
            contactList.addView(TextView(this).apply {
                text = "No trusted numbers saved yet."
                textSize = 14f
                setTextColor(Color.rgb(95, 85, 100))
            }, fullWidthWrap())
            return
        }

        contacts.forEachIndexed { index, number ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            row.addView(TextView(this).apply {
                text = "Contact ${index + 1}"
                textSize = 16f
                setTextColor(Color.rgb(49, 27, 74))
                contentDescription = "Saved trusted contact ${index + 1}. Number hidden."
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(Button(this).apply {
                text = "Remove"
                setOnClickListener { removeTrustedNumber(number) }
            }, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ))
            contactList.addView(row, fullWidthWrap())
        }
    }

    private fun saveContacts() {
        preferences.edit()
            .putString(CONTACTS_KEY, JSONArray(contacts).toString())
            .remove(CONTACT_KEY)
            .apply()
    }

    private fun toggleAutomaticAlerts() {
        if (preferences.getBoolean(AUTO_MODE_KEY, false) && hasAutomaticAlertPermissions()) {
            preferences.edit().putBoolean(AUTO_MODE_KEY, false).apply()
            updateAutoModeUi()
            statusText.text = "Automatic emergency alerts are off."
            return
        }
        if (contacts.isEmpty()) {
            statusText.text = "Add at least one trusted number before enabling automatic alerts."
            phoneField.requestFocus()
            return
        }
        pendingAutoModeEnable = true
        requestPermissions(
            arrayOf(
                Manifest.permission.SEND_SMS,
                Manifest.permission.CALL_PHONE,
                Manifest.permission.READ_PHONE_STATE
            ),
            AUTO_MODE_PERMISSION_REQUEST
        )
    }

    private fun hasAutomaticAlertPermissions(): Boolean =
        arrayOf(
            Manifest.permission.SEND_SMS,
            Manifest.permission.CALL_PHONE,
            Manifest.permission.READ_PHONE_STATE
        ).all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    private fun updateAutoModeUi() {
        val enabled = preferences.getBoolean(AUTO_MODE_KEY, false) &&
            hasAutomaticAlertPermissions()
        autoModeText.text = if (enabled) {
            "Automatic mode is ON: every alert texts all saved contacts; emergency and double-tap panic alerts also call each in saved order."
        } else {
            "Automatic mode is OFF. Enable it once to allow alert texts and emergency calls without per-alert confirmation."
        }
        autoModeButton.text = if (enabled) {
            "Turn off automatic alerts"
        } else {
            "Enable automatic alerts"
        }
    }

    private fun configureFirebase() {
        try {
            firebaseApp = FirebaseApp.initializeApp(this)
            firebaseApp?.let(AppCheckInstaller::install)
        } catch (_: IllegalStateException) {
            firebaseApp = null
        }
    }

    private fun isFirebaseConfigured(): Boolean = firebaseApp != null

    private fun ensureFirebaseUser(onReady: (FirebaseAuth) -> Unit) {
        if (!isFirebaseConfigured()) {
            statusText.text = "Nearby responder service is not configured. Add the Firebase app configuration first."
            return
        }
        val auth = FirebaseAuth.getInstance()
        val currentUser = auth.currentUser
        if (currentUser != null) {
            onReady(auth)
        } else {
            auth.signInAnonymously()
                .addOnSuccessListener { onReady(auth) }
                .addOnFailureListener {
                    statusText.text = "Could not connect to nearby responders. Check your internet connection."
                }
        }
    }

    private fun callNearbyFunction(
        name: String,
        data: Map<String, Any>,
        onSuccess: (Map<*, *>?) -> Unit,
        onFailure: (String) -> Unit
    ) {
        if (!isFirebaseConfigured()) {
            onFailure("Nearby responder service is not configured yet.")
            return
        }
        FirebaseFunctions.getInstance(FirebaseApp.getInstance(), FUNCTIONS_REGION)
            .getHttpsCallable(name)
            .call(data)
            .addOnSuccessListener { result ->
                @Suppress("UNCHECKED_CAST")
                onSuccess(result.getData() as? Map<*, *>)
            }
            .addOnFailureListener { error ->
                onFailure(error.localizedMessage ?: "Nearby responder service is unavailable.")
            }
    }

    private fun toggleNearbyEmergencySharing() {
        val enabled = preferences.getBoolean(NEARBY_SHARING_KEY, false)
        if (enabled) {
            preferences.edit().putBoolean(NEARBY_SHARING_KEY, false).apply()
            statusText.text = "Nearby emergency sharing is off."
        } else {
            if (!isFirebaseConfigured()) {
                statusText.text = "Add google-services.json and deploy the Firebase backend before enabling nearby sharing."
                return
            }
            preferences.edit().putBoolean(NEARBY_SHARING_KEY, true).apply()
            statusText.text = "Nearby sharing enabled. Emergency alerts will include your location for opted-in responders within 1 km."
        }
        updateNearbyUi()
    }

    private fun updateNearbyUi() {
        if (!::nearbySharingText.isInitialized || !::nearbySharingButton.isInitialized) return
        val enabled = preferences.getBoolean(NEARBY_SHARING_KEY, false)
        nearbySharingText.text = if (enabled) {
            "Nearby sharing is ON. An emergency or panic alert can share your location with opted-in responders within 1 km."
        } else {
            "Nearby sharing is OFF. Your emergency location is not sent to nearby app users."
        }
        nearbySharingButton.text = if (enabled) {
            "Turn off nearby emergency sharing"
        } else {
            "Enable nearby emergency sharing"
        }
    }

    private fun toggleResponderAvailability() {
        if (isResponderAvailable) {
            stopResponderAvailability(updateServer = true)
            statusText.text = "You are no longer available to help nearby users."
            return
        }
        if (!isFirebaseConfigured()) {
            statusText.text = "Add google-services.json and deploy the Firebase backend before joining nearby responders."
            return
        }
        pendingResponderEnable = true
        val requestedPermissions = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (android.os.Build.VERSION.SDK_INT >= 33 && !hasNotificationPermission()) {
            requestedPermissions.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        requestPermissions(requestedPermissions.toTypedArray(), RESPONDER_PERMISSION_REQUEST)
    }

    private fun hasNotificationPermission(): Boolean =
        android.os.Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED

    private fun updateResponderUi() {
        if (!::responderModeText.isInitialized || !::responderModeButton.isInitialized) return
        responderModeText.text = if (isResponderAvailable) {
            "Available to help is ON while Panchii stays open. Your location is shared with the server and expires shortly after you leave."
        } else {
            "Opt in to receive emergency notifications from people within 1 km. Availability ends when you leave Panchii."
        }
        responderModeButton.text = if (isResponderAvailable) {
            "Stop being available to help"
        } else {
            "Become available to help"
        }
    }

    private fun enableResponderAvailability() {
        if (!hasLocationPermission() || !hasNotificationPermission()) {
            statusText.text = "Location and notification permissions are needed for nearby responder mode."
            return
        }
        ensureFirebaseUser {
            statusText.text = "Finding your location to enable nearby responder mode."
            requestCurrentLocation { location ->
                if (location == null) {
                    statusText.text = "Could not get a current location. Nearby responder mode was not enabled."
                    return@requestCurrentLocation
                }
                isResponderAvailable = true
                updateResponderUi()
                updateResponderLocation(location)
                startResponderLocationUpdates()
                registerResponderDevice()
            }
        }
    }

    private fun startResponderLocationUpdates() {
        if (!isResponderAvailable || !hasLocationPermission()) return
        val manager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER).forEach { provider ->
            try {
                if (manager.isProviderEnabled(provider)) {
                    manager.requestLocationUpdates(
                        provider,
                        LOCATION_UPDATE_INTERVAL_MS,
                        LOCATION_UPDATE_MIN_DISTANCE_METERS,
                        responderLocationListener,
                        Looper.getMainLooper()
                    )
                }
            } catch (_: SecurityException) {
                statusText.text = "Location permission was revoked; nearby responder mode has stopped."
                stopResponderAvailability(updateServer = true)
            } catch (_: IllegalArgumentException) {
                // This provider is unavailable on the device.
            }
        }
    }

    private fun updateResponderLocation(location: Location) {
        if (!isResponderAvailable || !isFirebaseConfigured()) return
        callNearbyFunction(
            "setResponderAvailability",
            mapOf(
                "active" to true,
                "latitude" to location.latitude,
                "longitude" to location.longitude
            ),
            onSuccess = {},
            onFailure = {
                statusText.text = "Could not update nearby responder availability: $it"
            }
        )
    }

    private fun stopResponderAvailability(updateServer: Boolean) {
        if (!isResponderAvailable) return
        isResponderAvailable = false
        try {
            val manager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
            manager.removeUpdates(responderLocationListener)
        } catch (_: SecurityException) {
            // Permission may have been revoked after responder mode started.
        }
        updateResponderUi()
        if (updateServer && isFirebaseConfigured()) {
            callNearbyFunction(
                "setResponderAvailability",
                mapOf("active" to false),
                onSuccess = {},
                onFailure = {
                    statusText.text = "Responder location will expire automatically; could not clear it immediately."
                }
            )
        }
    }

    private fun registerResponderDevice() {
        FirebaseMessaging.getInstance().token
            .addOnSuccessListener { token ->
                callNearbyFunction(
                    "registerResponderDevice",
                    mapOf("token" to token),
                    onSuccess = {},
                    onFailure = {
                        statusText.text = "Could not register for emergency notifications: $it"
                    }
                )
            }
            .addOnFailureListener {
                statusText.text = "Could not prepare emergency notifications. Check notification settings."
            }
    }

    private fun notifyNearbyResponders(location: Location?) {
        if (!preferences.getBoolean(NEARBY_SHARING_KEY, false)) return
        if (location == null) {
            statusText.text = "Nearby alert was not sent because no current location was available. Saved contacts are still being alerted."
            return
        }
        ensureFirebaseUser {
            callNearbyFunction(
                "sendNearbyEmergencyAlert",
                mapOf(
                    "latitude" to location.latitude,
                    "longitude" to location.longitude
                ),
                onSuccess = { result ->
                    val count = (result?.get("notified") as? Number)?.toInt() ?: 0
                    statusText.text = if (count > 0) {
                        "Nearby emergency notification sent to $count opted-in device(s)."
                    } else {
                        "No opted-in responders with notifications were found within 1 km."
                    }
                },
                onFailure = {
                    statusText.text = "Could not send nearby alert: $it. Saved contacts are still being alerted."
                }
            )
        }
    }

    private fun openDialer() {
        val number = contacts.firstOrNull().orEmpty()
        if (number.isBlank()) {
            statusText.text = "Save a trusted contact number before calling."
            phoneField.requestFocus()
            return
        }

        try {
            startActivity(Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", number, null)))
        } catch (_: ActivityNotFoundException) {
            statusText.text = "No phone dialer is available on this device."
            Toast.makeText(this, statusText.text, Toast.LENGTH_LONG).show()
        }
    }

    private fun alertButton(label: String, color: Int, type: AlertType): Button =
        Button(this).apply {
            text = label
            textSize = 17f
            isAllCaps = false
            setTextColor(Color.WHITE)
            setBackgroundColor(color)
            minHeight = dp(76)
            contentDescription = label
            setOnClickListener { onAlertTap(type) }
        }

    private fun onAlertTap(type: AlertType) {
        val now = System.currentTimeMillis()
        if (pendingAlert != null && now - pendingSince <= DOUBLE_TAP_WINDOW_MS) {
            handler.removeCallbacks(dispatchPendingAlert)
            pendingAlert = null
            dispatchAlert(AlertType.EMERGENCY)
            return
        }

        handler.removeCallbacks(dispatchPendingAlert)
        pendingAlert = type
        pendingSince = now
        statusText.text = "Tap any alert again within 2 seconds to escalate to EMERGENCY."
        handler.postDelayed(dispatchPendingAlert, DOUBLE_TAP_WINDOW_MS)
    }

    private fun dispatchAlert(type: AlertType) {
        if (contacts.isEmpty()) {
            statusText.text = "Add at least one trusted number before sending an alert."
            phoneField.requestFocus()
            return
        }

        val automatic = preferences.getBoolean(AUTO_MODE_KEY, false) &&
            hasAutomaticAlertPermissions()
        if (!automatic) {
            statusText.text = "Automatic alerts are off. Opening a message draft for the first contact."
            if (type == AlertType.EMERGENCY) {
                notifyNearbyResponders(getRecentLocation())
            }
            openMessageComposer(type)
            if (type == AlertType.EMERGENCY) openDialer()
            return
        }

        if (type == AlertType.EMERGENCY) {
            if (!hasLocationPermission()) {
                pendingEmergencyLocationPermission = true
                statusText.text = "Allow location to include your current location in the emergency text."
                requestPermissions(
                    arrayOf(
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION
                    ),
                    EMERGENCY_LOCATION_PERMISSION_REQUEST
                )
                return
            }
            statusText.text = "Getting your current location for the emergency alert."
            requestCurrentLocation { location ->
                sendAutomaticAlert(type, location)
            }
            return
        }

        sendAutomaticAlert(type, getRecentLocation())
    }

    private fun sendAutomaticAlert(type: AlertType, location: Location?) {
        val message = buildMessage(type, location)
        val failedNumbers = sendTextToContacts(message)
        statusText.text = if (failedNumbers.isEmpty()) {
            if (location == null) {
                "Alert message submitted without a location. Location was unavailable or permission was denied."
            } else {
                "Alert with location submitted for all saved contacts. Carrier delivery may take time."
            }
        } else {
            "Could not submit messages to: ${failedNumbers.joinToString()}"
        }
        if (type == AlertType.EMERGENCY) {
            startCallSequence(contacts.toList())
            notifyNearbyResponders(location)
        }
    }

    private fun openMessageComposer(type: AlertType) {
        val phoneNumber = contacts.firstOrNull() ?: return
        val location = getRecentLocation()
        val message = buildMessage(type, location)
        val intent = Intent(Intent.ACTION_SENDTO).apply {
            data = Uri.fromParts("smsto", phoneNumber, null)
            putExtra("sms_body", message)
        }
        try {
            startActivity(intent)
            statusText.text = if (location == null) {
                "Review and send the alert. No recent location was available."
            } else {
                "Review the message in your SMS app, then press Send."
            }
        } catch (_: ActivityNotFoundException) {
            statusText.text = "No SMS app is available. Set one up, then try again."
            Toast.makeText(this, statusText.text, Toast.LENGTH_LONG).show()
        }
    }

    private fun sendTextToContacts(message: String): List<String> {
        val failedNumbers = mutableListOf<String>()
        try {
            @Suppress("DEPRECATION")
            val smsManager = SmsManager.getDefault()
            contacts.forEach { number ->
                try {
                    val parts = smsManager.divideMessage(message)
                    if (parts.size > 1) {
                        smsManager.sendMultipartTextMessage(number, null, parts, null, null)
                    } else {
                        smsManager.sendTextMessage(number, null, message, null, null)
                    }
                } catch (_: SecurityException) {
                    failedNumbers.add(number)
                } catch (_: IllegalArgumentException) {
                    failedNumbers.add(number)
                }
            }
        } catch (_: UnsupportedOperationException) {
            return contacts.toList()
        } catch (_: SecurityException) {
            return contacts.toList()
        }
        return failedNumbers
    }

    private fun startCallSequence(numbers: List<String>) {
        if (!hasAutomaticAlertPermissions()) {
            statusText.text = "Call permissions are no longer available; emergency calls were not started."
            return
        }
        callQueue = numbers
        nextCallIndex = 0
        callSequenceActive = true
        currentCallWasActive = false
        stopCallsButton.visibility = android.view.View.VISIBLE
        try {
            @Suppress("DEPRECATION")
            telephonyManager.listen(callStateListener, PhoneStateListener.LISTEN_CALL_STATE)
            callNextContact()
        } catch (_: SecurityException) {
            stopCallSequence("Phone-state permission is unavailable; automatic calls could not start.")
        } catch (_: UnsupportedOperationException) {
            stopCallSequence("This device does not support automatic call sequencing.")
        }
    }

    private fun callNextContact() {
        if (!callSequenceActive) return
        handler.removeCallbacks(callSetupTimeout)
        handler.removeCallbacks(advanceCallSequence)
        if (nextCallIndex >= callQueue.size) {
            stopCallSequence("Emergency call sequence finished.")
            return
        }

        val number = callQueue[nextCallIndex]
        nextCallIndex += 1
        currentCallWasActive = false
        statusText.text = "Calling saved contact $nextCallIndex of ${callQueue.size}. The next call starts when this call ends."
        try {
            startActivity(Intent(Intent.ACTION_CALL, Uri.fromParts("tel", number, null)))
            handler.postDelayed(callSetupTimeout, CALL_SETUP_TIMEOUT_MS)
        } catch (_: ActivityNotFoundException) {
            statusText.text = "No phone service is available; trying the next saved contact."
            handler.postDelayed(advanceCallSequence, CALL_END_DELAY_MS)
        } catch (_: SecurityException) {
            stopCallSequence("Call permission is unavailable; remaining calls were stopped.")
        } catch (_: IllegalArgumentException) {
            statusText.text = "Invalid phone number; trying the next saved contact."
            handler.postDelayed(advanceCallSequence, CALL_END_DELAY_MS)
        }
    }

    private fun stopCallSequence(message: String?) {
        handler.removeCallbacks(callSetupTimeout)
        handler.removeCallbacks(advanceCallSequence)
        if (callSequenceActive) {
            try {
                @Suppress("DEPRECATION")
                telephonyManager.listen(callStateListener, PhoneStateListener.LISTEN_NONE)
            } catch (_: SecurityException) {
                // Permission may have been revoked while the sequence was active.
            }
        }
        callSequenceActive = false
        currentCallWasActive = false
        callQueue = emptyList()
        nextCallIndex = 0
        if (::stopCallsButton.isInitialized) {
            stopCallsButton.visibility = android.view.View.GONE
        }
        if (message != null && ::statusText.isInitialized) {
            statusText.text = message
        }
    }

    private fun buildMessage(type: AlertType, location: Location?): String {
        val body = when (type) {
            AlertType.UNCOMFORTABLE -> "I feel uncomfortable. Please check in with me."
            AlertType.FOLLOWED -> "Someone is following me. Please contact me now."
            AlertType.EMERGENCY -> "EMERGENCY: I need help now. Please contact me immediately."
        }
        val locationText = location?.let {
            val mapUrl = "https://maps.google.com/?q=${it.latitude},${it.longitude}"
            "\nMy recent location: $mapUrl"
        } ?: if (type == AlertType.EMERGENCY) {
            "\nMy current location could not be retrieved."
        } else {
            ""
        }
        return "Panchii alert: $body$locationText"
    }

    private fun hasLocationPermission(): Boolean =
        checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED ||
            checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    private fun requestCurrentLocation(onResult: (Location?) -> Unit) {
        if (!hasLocationPermission()) {
            onResult(null)
            return
        }

        val manager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
            .filter { provider ->
                try {
                    manager.isProviderEnabled(provider)
                } catch (_: IllegalArgumentException) {
                    false
                }
            }
        if (providers.isEmpty()) {
            onResult(getRecentLocation())
            return
        }

        var completed = false
        var providerIndex = 0
        var cancellationSignal: CancellationSignal? = null
        lateinit var timeout: Runnable
        fun finish(location: Location?) {
            if (completed) return
            completed = true
            handler.removeCallbacks(timeout)
            cancellationSignal?.cancel()
            onResult(location?.takeIf(::isRecentLocation) ?: getRecentLocation())
        }
        fun tryNextProvider() {
            if (completed) return
            if (providerIndex >= providers.size) {
                finish(null)
                return
            }
            val provider = providers[providerIndex++]
            try {
                cancellationSignal = CancellationSignal()
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                    manager.getCurrentLocation(
                        provider,
                        cancellationSignal,
                        Executor { command -> handler.post(command) }
                    ) { location ->
                        if (location != null) finish(location) else tryNextProvider()
                    }
                } else {
                    val listener = object : LocationListener {
                        override fun onLocationChanged(location: Location) = finish(location)
                    }
                    @Suppress("DEPRECATION")
                    manager.requestSingleUpdate(provider, listener, Looper.getMainLooper())
                    handler.postDelayed(timeout, LOCATION_TIMEOUT_MS)
                }
            } catch (_: SecurityException) {
                tryNextProvider()
            } catch (_: IllegalArgumentException) {
                tryNextProvider()
            }
        }

        timeout = Runnable {
            cancellationSignal?.cancel()
            finish(null)
        }
        handler.postDelayed(timeout, LOCATION_TIMEOUT_MS)
        tryNextProvider()
    }

    private fun isRecentLocation(location: Location): Boolean {
        val age = System.currentTimeMillis() - location.time
        return age in 0..MAX_LOCATION_AGE_MS
    }

    private fun getRecentLocation(): Location? {
        val hasFineLocation = checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        val hasCoarseLocation = checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED
        if (!hasFineLocation && !hasCoarseLocation) return null

        val manager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val candidates = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)
            .mapNotNull { provider ->
                try {
                    manager.getLastKnownLocation(provider)
                } catch (_: SecurityException) {
                    null
                } catch (_: IllegalArgumentException) {
                    null
                }
            }
            .filter(::isRecentLocation)
        return candidates.maxByOrNull { it.time }
    }

    private fun fullWidthWrap() = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT
    )

    private fun buttonLayoutParams() = fullWidthWrap().apply {
        bottomMargin = dp(14)
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private enum class AlertType {
        UNCOMFORTABLE,
        FOLLOWED,
        EMERGENCY
    }

    private companion object {
        const val PREFERENCES_NAME = "safestep_preferences"
        const val CONTACT_KEY = "trusted_contact"
        const val CONTACTS_KEY = "trusted_contacts"
        const val AUTO_MODE_KEY = "automatic_alerts_enabled"
        const val DOUBLE_TAP_WINDOW_MS = 2_000L
        const val MAX_LOCATION_AGE_MS = 5 * 60 * 1_000L
        const val CALL_SETUP_TIMEOUT_MS = 30_000L
        const val CALL_END_DELAY_MS = 1_500L
        const val AUTO_MODE_PERMISSION_REQUEST = 102
        const val EMERGENCY_LOCATION_PERMISSION_REQUEST = 103
        const val LOCATION_TIMEOUT_MS = 12_000L
        const val RESPONDER_PERMISSION_REQUEST = 104
        const val FUNCTIONS_REGION = "asia-south1"
        const val NEARBY_SHARING_KEY = "nearby_emergency_sharing_enabled"
        const val LOCATION_UPDATE_INTERVAL_MS = 30_000L
        const val LOCATION_UPDATE_MIN_DISTANCE_METERS = 50f
        const val MINIMUM_PHONE_DIGITS = 7
    }
}
