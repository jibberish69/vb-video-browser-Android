package android.os

/**
 * 🧩 Stand-in for Android's Parcelable, so the phone's data/Models.kt compiles for the PC as it
 * is. On the PC nothing is parcelled, so it's empty.
 */
interface Parcelable
