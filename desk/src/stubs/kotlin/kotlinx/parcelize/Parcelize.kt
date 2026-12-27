package kotlinx.parcelize

/**
 * 🧩 Stand-in for the Parcelize annotation, so the phone's data/Models.kt compiles for the PC as
 * it is. Without the Android compiler plugin it does nothing.
 */
@Target(AnnotationTarget.CLASS)
@Retention(AnnotationRetention.BINARY)
annotation class Parcelize
