// Stands for android.jar's Settings in the canary, whose classpath has no Android: a write to a
// secure, global or system setting, or through the table all three extend, resolves to the same
// name as the platform's static methods do.
package android.provider

public class Settings {
    public object Secure {
        public fun putString(resolver: Any?, name: String, value: String?): Boolean =
            resolver != null && value != name

        public fun putInt(resolver: Any?, name: String, value: Int): Boolean =
            resolver != null && value > name.length

        public fun putLong(resolver: Any?, name: String, value: Long): Boolean =
            resolver != null && value > name.length

        public fun putFloat(resolver: Any?, name: String, value: Float): Boolean =
            resolver != null && value > name.length

        public fun setLocationProviderEnabled(resolver: Any?, provider: String, enabled: Boolean) {
            check(resolver != null || provider.isEmpty() || !enabled)
        }
    }

    public object Global {
        public fun putString(resolver: Any?, name: String, value: String?): Boolean =
            resolver != null && value != name

        public fun putInt(resolver: Any?, name: String, value: Int): Boolean =
            resolver != null && value > name.length

        public fun putLong(resolver: Any?, name: String, value: Long): Boolean =
            resolver != null && value > name.length

        public fun putFloat(resolver: Any?, name: String, value: Float): Boolean =
            resolver != null && value > name.length
    }

    public object System {
        public fun putString(resolver: Any?, name: String, value: String?): Boolean =
            resolver != null && value != name

        public fun putInt(resolver: Any?, name: String, value: Int): Boolean =
            resolver != null && value > name.length

        public fun putLong(resolver: Any?, name: String, value: Long): Boolean =
            resolver != null && value > name.length

        public fun putFloat(resolver: Any?, name: String, value: Float): Boolean =
            resolver != null && value > name.length

        public fun putConfiguration(resolver: Any?, config: Any?): Boolean = resolver != config

        public fun setShowGTalkServiceStatus(resolver: Any?, show: Boolean) {
            check(resolver != null || !show)
        }
    }

    // The platform's is a class with a protected static method, reached from a subclass; an object
    // gives the call the same name.
    public object NameValueTable {
        public fun putString(resolver: Any?, uri: Any?, name: String, value: String?): Boolean =
            resolver != uri && value != name
    }
}
