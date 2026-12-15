package app.videobrowser.tv

import android.content.Context

/**
 * 🧠 What VB TV knows while it runs: the link to the paired phone, the phone's public library and
 * the pictures. All of it is in memory: it is fetched again each time Home opens after Back.
 */
object TvSession {
    @Volatile var link: PhoneLink? = null
        private set
    @Volatile var library: TvLibrary? = null
    @Volatile var thumbs: Thumbs? = null
        private set

    /** The link to the paired phone, made once; null when the TV isn't paired yet. */
    fun connect(context: Context): PhoneLink? {
        link?.let { return it }
        val phone = PairedPhone.load(context) ?: return null
        return use(PhoneLink(TvIdentity.get(context), phone))
    }

    /** Starts using [l] (after pairing, or in tests), dropping whatever was known before. */
    fun use(l: PhoneLink): PhoneLink {
        clear()
        link = l
        thumbs = Thumbs(l)
        return l
    }

    /** Reads the library again, sending the rev we have so an unchanged one costs nothing. */
    fun refresh(): TvLibrary? {
        val l = link ?: return null
        l.library(library?.rev)?.let { library = it }
        return library
    }

    /**
     * Lets go of the library and the pictures but keeps the link (which holds no names): for when
     * the user leaves VB TV with Back, so nothing of the phone's stays in memory meanwhile.
     */
    fun dropContent() {
        thumbs?.clear()
        thumbs = link?.let { Thumbs(it) }
        library = null
    }

    fun clear() {
        thumbs?.clear()
        thumbs = null
        library = null
        link = null
    }
}
