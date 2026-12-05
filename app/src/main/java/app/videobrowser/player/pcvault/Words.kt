package app.videobrowser.player.pcvault

/** 🔑 The 256 recovery words, one for each value a byte can have (in this order: it must never change). */
object Words {
    val list: List<String> = (
        "acid actor adult agent air alarm album alley amber anchor angel ankle apple april arch arena " +
        "army arrow atlas atom aunt autumn baby badge bacon bag baker ball bamboo banana band bank " +
        "barn basin basket bath beach bean bear bed bee bell belt bench berry bike bird blade " +
        "blanket boat bone book boot bottle bowl box brain branch bread brick bridge broom brush bucket " +
        "bulb bus butter button cabin cable cactus cake camel camera camp candle canoe canyon card carpet " +
        "castle cat cave chain chair chalk cheese cherry chest chief circle city clay cliff clock cloud " +
        "clover coach coast cocoa coffee coin comet cook copper coral corn cotton couch cow crab crane " +
        "cream crow crown cube cup curtain daisy dance deer desk diamond dice dish dog doll dolphin " +
        "door dragon dream dress drum duck eagle earth echo egg elbow elephant engine envelope eye fabric " +
        "falcon farm feather fence fern field finger fire fish flag flame flute fog forest fork fossil " +
        "fox frame frog fruit garden garlic gate ghost giant glass glove goat gold grape grass guitar " +
        "hammer harbor hat hawk heart hedge helmet hill honey horse house island ivory jacket jar jelly " +
        "jewel jungle kettle key king kite kitten knee ladder lake lamp leaf lemon lion lizard lock " +
        "log lotus magnet maple map marble mask meadow melon mirror monkey moon moss mountain mouse mug " +
        "needle nest noodle north nut oak ocean olive onion orange otter owl paddle palm panda paper " +
        "parrot peach pearl pencil pepper piano pillow pilot pine pizza planet plum pocket pond pony potato "
        ).trim().split(' ')

    val index: Map<String, Int> = list.withIndex().associate { (i, w) -> w to i }
}
