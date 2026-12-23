package io.github.gittezla.lorecue

import org.json.JSONArray
import org.json.JSONObject

/**
 * A stand-in for "Strange Case of Dr. Jekyll and Mr. Hyde" by Robert Louis Stevenson (1886, public domain). It has the
 * real chapters in their real proportions. The start of each shown chapter is the original text, the rest repeats it.
 */
object DemoText {
    const val KEY = "jekyll-and-hyde"
    const val ITEM = "jekyll"
    const val TITLE = "The Strange Case of Dr. Jekyll and Mr. Hyde"
    const val DURATION = 10_320.0

    /** Chapter titles and their approximate number of words. */
    private val chapters = listOf(
        "Story of the Door" to 2400, "Search for Mr. Hyde" to 3400, "Dr. Jekyll Was Quite at Ease" to 800, "The Carew Murder Case" to 1950,
        "Incident of the Letter" to 1950, "Incident of Dr. Lanyon" to 1250, "Incident at the Window" to 450, "The Last Night" to 5100,
        "Dr. Lanyon\u2019s Narrative" to 2500, "Henry Jekyll\u2019s Full Statement of the Case" to 7000,
    )
    val chapterTitles = chapters.map { it.first }

    private val door = listOf(
        listOf(
            "Mr. Utterson the lawyer was a man of a rugged countenance that was never lighted by a smile; cold, scanty and embarrassed in discourse; backward in sentiment; lean, long, dusty, dreary and yet somehow lovable.",
            "At friendly meetings, and when the wine was to his taste, something eminently human beaconed from his eye; something indeed which never found its way into his talk, but which spoke not only in these silent symbols of the after-dinner face, but more often and loudly in the acts of his life.",
            "He was austere with himself; drank gin when he was alone, to mortify a taste for vintages; and though he enjoyed the theatre, had not crossed the doors of one for twenty years.",
        ),
        listOf(
            "It chanced on one of these rambles that their way led them down a by-street in a busy quarter of London.",
            "The street was small and what is called quiet, but it drove a thriving trade on the weekdays.",
        ),
    )
    private val search = listOf(
        listOf(
            "That evening Mr. Utterson came home to his bachelor house in sombre spirits and sat down to dinner without relish.",
            "It was his custom of a Sunday, when this meal was over, to sit close by the fire, a volume of some dry divinity on his reading desk, until the clock of the neighbouring church rang out the hour of twelve, when he would go soberly and gratefully to bed.",
            "On this night however, as soon as the cloth was taken away, he took up a candle and went into his business room.",
        ),
    )
    private val letter = listOf(
        listOf(
            "It was late in the afternoon, when Mr. Utterson found his way to Dr. Jekyll\u2019s door, where he was at once admitted by Poole, and carried down by the kitchen offices and across a yard which had once been a garden, to the building which was indifferently known as the laboratory or dissecting rooms.",
            "The doctor had bought the house from the heirs of a celebrated surgeon; and his own tastes being rather chemical than anatomical, had changed the destination of the block at the bottom of the garden.",
            "It was the first time that the lawyer had been received in that part of his friend\u2019s quarters; and he eyed the dingy, windowless structure with curiosity, and gazed round with a distasteful sense of strangeness as he crossed the theatre, once crowded with eager students and now lying gaunt and silent.",
        ),
        listOf(
            "The fire burned in the grate; a lamp was set lighted on the chimney shelf, for even in the houses the fog began to lie thickly; and there, close up to the warmth, sat Dr. Jekyll, looking deathly sick.",
            "He did not rise to meet his visitor, but held out a cold hand and bade him welcome in a changed voice.",
        ),
        listOf("\u201cAnd now,\u201d said Mr. Utterson, as soon as Poole had left them, \u201cyou have heard the news?\u201d"),
        listOf("The doctor shuddered.", "\u201cThey were crying it in the square,\u201d he said.", "\u201cI heard them in my dining-room.\u201d"),
        listOf(
            "\u201cOne word,\u201d said the lawyer.", "\u201cCarew was my client, but so are you, and I want to know what I am doing.",
            "You have not been mad enough to hide this fellow?\u201d",
        ),
        listOf(
            "\u201cUtterson, I swear to God,\u201d cried the doctor, \u201cI swear to God I will never set eyes on him again.",
            "I bind my honour to you that I am done with him in this world.", "It is all at an end.",
            "And indeed he does not want my help; you do not know him as I do; he is safe, he is quite safe; mark my words, he will never more be heard of.\u201d",
        ),
        listOf(
            "The lawyer listened gloomily; he did not like his friend\u2019s feverish manner.",
            "\u201cYou seem pretty sure of him,\u201d said he; \u201cand for your sake, I hope you may be right.", "If it came to a trial, your name might appear.\u201d",
        ),
    )

    private class Paragraph(val heading: Boolean, val sentences: List<String>)

    private val paragraphs = ArrayList<Paragraph>()
    private val chapterParagraphs = ArrayList<Int>()

    /** First sentence of each chapter, and the number of sentences at the end. */
    val starts = ArrayList<Int>()
    val sentences: List<String>
    val times: List<Double>

    init {
        var count = 0
        for ((i, chapter) in chapters.withIndex()) {
            chapterParagraphs += paragraphs.size
            starts += count
            paragraphs += Paragraph(true, listOf(chapter.first))
            count++
            val source = when (i) {
                1 -> search + door
                4 -> letter + search
                else -> door + search
            }
            var words = 0
            var p = 0
            while (words < chapter.second) {
                val s = source[p++ % source.size]
                paragraphs += Paragraph(false, s)
                count += s.size
                words += s.sumOf { it.split(' ').size }
            }
        }
        starts += count
        sentences = paragraphs.flatMap { it.sentences }
        val total = sentences.sumOf { it.length + 12 }
        var at = 0
        times = sentences.map { s -> (at * DURATION / total).also { at += s.length + 12 } }
    }

    /** The first sentence from [chapter] on that contains [words]. */
    fun sentence(chapter: Int, words: String): Int = (starts[chapter] until sentences.size).first { words in sentences[it] }

    fun text(): String {
        var n = 0
        val list = JSONArray()
        for (p in paragraphs) {
            val o = JSONObject().put("heading", p.heading).put("sentences", JSONArray(p.sentences))
            o.put("times", JSONArray(p.sentences.indices.map { times[n + it] }))
            n += p.sentences.size
            list.put(o)
        }
        val marks = JSONArray()
        chapters.forEachIndexed { i, c -> marks.put(JSONObject().put("title", c.first).put("paragraph", chapterParagraphs[i])) }
        return JSONObject().put("format", 1).put("key", KEY).put("itemId", ITEM).put("title", TITLE).put("version", "v1")
            .put("duration", DURATION).put("chapters", marks).put("images", JSONArray()).put("paragraphs", list).toString()
    }
}

/** "Frankenstein" by Mary Shelley (public domain) as an e-book without audio. Every chapter repeats the start of chapter 5. */
object DemoFrankenstein {
    const val KEY = "frankenstein"
    private const val CHAPTERS = 24
    private const val REPEATS = 12

    private val passage = listOf(
        listOf(
            "It was on a dreary night of November that I beheld the accomplishment of my toils.",
            "With an anxiety that almost amounted to agony, I collected the instruments of life around me, that I might infuse a spark of being into the lifeless thing that lay at my feet.",
            "It was already one in the morning; the rain pattered dismally against the panes, and my candle was nearly burnt out, when, by the glimmer of the half-extinguished light, I saw the dull yellow eye of the creature open; it breathed hard, and a convulsive motion agitated its limbs.",
        ),
        listOf(
            "How can I describe my emotions at this catastrophe, or how delineate the wretch whom with such infinite pains and care I had endeavoured to form?",
            "His limbs were in proportion, and I had selected his features as beautiful.", "Beautiful!", "Great God!",
            "His yellow skin scarcely covered the work of muscles and arteries beneath; his hair was of a lustrous black, and flowing; his teeth of a pearly whiteness; but these luxuriances only formed a more horrid contrast with his watery eyes.",
        ),
    )

    /** First sentence of a chapter, counted from 1. */
    fun start(chapter: Int): Int = (chapter - 1) * (1 + REPEATS * passage.sumOf { it.size })

    fun text(): String {
        val paragraphs = JSONArray()
        val chapters = JSONArray()
        for (c in 1..CHAPTERS) {
            chapters.put(JSONObject().put("title", "Chapter $c").put("paragraph", paragraphs.length()))
            paragraphs.put(JSONObject().put("heading", true).put("sentences", JSONArray(listOf("Chapter $c"))))
            repeat(REPEATS) { for (p in passage) paragraphs.put(JSONObject().put("heading", false).put("sentences", JSONArray(p))) }
        }
        return JSONObject().put("format", 1).put("key", KEY).put("itemId", KEY).put("title", "Frankenstein").put("version", "v1").put("duration", 0)
            .put("chapters", chapters).put("images", JSONArray()).put("paragraphs", paragraphs).toString()
    }
}

/** What somebody knows after each chapter. Written for the demo. */
object DemoKnowledge {
    private fun person(name: String, role: String, events: String, portrait: String = "", aliases: List<String> = emptyList(), appears: Boolean = true) =
        JSONObject().put("name", name).put("aliases", JSONArray(aliases)).put("role", role).put("appears", appears).put("events", events).put("portrait", portrait)

    private fun term(name: String, kind: String, text: String, aliases: List<String> = emptyList()) =
        JSONObject().put("name", name).put("aliases", JSONArray(aliases)).put("kind", kind).put("text", text)

    private fun relation(a: String, kind: String, b: String, text: String) = JSONObject().put("a", a).put("kind", kind).put("b", b).put("text", text)

    private fun chapter(index: Int, summary: String, people: List<JSONObject>, terms: List<JSONObject> = emptyList(), relations: List<JSONObject> = emptyList()) =
        JSONObject().put("index", index).put("title", DemoText.chapterTitles[index]).put("from", DemoText.starts[index]).put("until", DemoText.starts[index + 1])
            .put("summary", summary).put("characters", JSONArray(people)).put("terms", JSONArray(terms)).put("relations", JSONArray(relations))

    private val chapters = listOf(
        chapter(
            0,
            "On a Sunday walk the lawyer Mr. Utterson and his cousin Richard Enfield pass a neglected door in a side street. Enfield remembers it. One night he saw a small man walk straight over a young girl and leave her screaming on the ground. The bystanders forced the man to pay a hundred pounds to her family. He let himself in through this door and came back with gold and a cheque signed by a well-known, respected man.\n\nEnfield suspects blackmail. The man called himself Hyde. Utterson already knows whose name was on the cheque, and the two agree never to speak of it again.",
            listOf(
                person("Mr. Utterson", "Lawyer in London", "Hears Enfield\u2019s story and asks about the key and the name of the man. He admits that he knows who signed the cheque.", "A reserved and strict lawyer whom people trust when they are in trouble. The story of the door worries him more than he shows.", listOf("Gabriel John Utterson", "the lawyer")),
                person("Richard Enfield", "Cousin of Mr. Utterson", "Tells how he caught Hyde after the attack on the girl and made him pay.", "A well-known man about town who walks with Utterson every Sunday. He prefers not to ask questions.", listOf("Mr. Enfield")),
                person("Edward Hyde", "Stranger with a key to the door", "Tramples a girl in the street and pays her family to avoid a scandal.", "A small man who fills everyone with disgust, although nobody can say what is wrong with him.", listOf("Mr. Hyde", "Hyde")),
            ),
            listOf(term("The door", "place", "A blistered door without bell or knocker in a busy side street. Hyde has the key.", listOf("Black Mail House"))),
            listOf(relation("Mr. Utterson", "cousin of", "Richard Enfield", "They take a walk together every Sunday.")),
        ),
        chapter(
            1,
            "At home Utterson takes the will of his friend Dr. Jekyll out of the safe. It leaves everything to Edward Hyde, even if Jekyll should only disappear for more than three months. Dr. Lanyon, an old friend of both men, has never heard of Hyde and broke with Jekyll years ago over his unscientific ideas.\n\nUtterson keeps watch at the door until he meets Hyde and sees his face. Around the corner he learns from the butler Poole that Hyde has his own key to the laboratory and that the servants have orders to obey him.",
            listOf(
                person("Mr. Utterson", "Lawyer and friend of Dr. Jekyll", "Reads the will again, questions Lanyon and waits at the door until Hyde comes. He fears that Hyde is blackmailing Jekyll.", "He keeps Jekyll\u2019s will and is alarmed by it. He believes his friend is paying for an old mistake.", listOf("Gabriel John Utterson", "the lawyer")),
                person("Dr. Henry Jekyll", "Doctor and client of Mr. Utterson", "Is not at home when Utterson calls. His will leaves everything to Hyde.", "A respected and wealthy doctor. Nobody can explain why he trusts a man like Hyde.", listOf("Dr. Jekyll", "Jekyll", "Harry Jekyll")),
                person("Edward Hyde", "Heir in Dr. Jekyll\u2019s will", "Is stopped by Utterson, shows him his face and gives him an address in Soho.", "Small and pale, with a feeling of deformity about him that nobody can point to. He comes and goes in Jekyll\u2019s laboratory with his own key.", listOf("Mr. Hyde", "Hyde")),
                person("Dr. Hastie Lanyon", "Doctor at Cavendish Square", "Tells Utterson that he has hardly seen Jekyll for ten years.", "A hearty, red-faced doctor who has been at odds with Jekyll for more than ten years about science.", listOf("Dr. Lanyon", "Lanyon")),
                person("Poole", "Butler of Dr. Jekyll", "Lets Utterson in and explains that the servants obey Hyde.", "Jekyll\u2019s loyal old butler."),
            ),
            listOf(
                term("The will", "object", "Jekyll\u2019s will, written in his own hand. Everything goes to Edward Hyde if Jekyll dies or is missing for more than three months."),
                term("The laboratory", "place", "The old dissecting rooms behind Jekyll\u2019s house. The door in the side street is its back entrance.", listOf("the dissecting rooms")),
                term("Soho", "place", "The part of London where Hyde has his rooms."),
            ),
            listOf(
                relation("Dr. Henry Jekyll", "client of", "Mr. Utterson", "Utterson keeps his will, but refused to help write it."),
                relation("Dr. Henry Jekyll", "has as his heir", "Edward Hyde", "The will leaves him everything."),
                relation("Dr. Hastie Lanyon", "former friend of", "Dr. Henry Jekyll", "They fell out more than ten years ago over Jekyll\u2019s research."),
                relation("Poole", "butler of", "Dr. Henry Jekyll", "He has served in the house for a long time."),
            ),
        ),
        chapter(
            2,
            "Two weeks later Utterson stays behind after a dinner at Jekyll\u2019s house and brings up the will. Jekyll does not want to talk about it. He assures his friend that he can be rid of Hyde whenever he chooses. Then he asks Utterson to see that Hyde gets what is his, should Jekyll no longer be there. Utterson promises it with a heavy heart.",
            listOf(
                person("Mr. Utterson", "Lawyer and friend of Dr. Jekyll", "Talks to Jekyll about the will and promises to stand up for Hyde\u2019s rights.", aliases = listOf("the lawyer")),
                person("Dr. Henry Jekyll", "Doctor and client of Mr. Utterson", "Turns pale when Hyde is mentioned, but says he can get rid of him at any time.", "A large, well-made man of fifty with a kind face. He says his position is a strange one and cannot be mended by talking.", listOf("Dr. Jekyll", "Jekyll")),
                person("Edward Hyde", "Heir in Dr. Jekyll\u2019s will", "Is the subject of the talk between Jekyll and Utterson.", aliases = listOf("Mr. Hyde", "Hyde"), appears = false),
            ),
        ),
        chapter(
            3,
            "Almost a year later a maid sees from her window how Hyde beats an old gentleman to death with a heavy cane. The victim is Sir Danvers Carew, a member of Parliament. He carried a letter to Utterson, so the police come to the lawyer first.\n\nUtterson recognises the broken cane. He gave it to Jekyll years ago. He takes Inspector Newcomen to Hyde\u2019s rooms in Soho. They find burnt papers and the other half of the cane, but Hyde is gone. Nobody knows his family, and there is no photograph of him.",
            listOf(
                person("Mr. Utterson", "Lawyer and friend of Dr. Jekyll", "Identifies the dead man and the cane, and leads the police to Hyde\u2019s rooms.", "He now has to protect a friend whose heir is wanted for murder. The murder weapon was once his own present to Jekyll.", listOf("Gabriel John Utterson", "the lawyer")),
                person("Edward Hyde", "Wanted for murder", "Beats Sir Danvers Carew to death without any reason and disappears.", "Wanted for the murder of Sir Danvers Carew. He has left his rooms in Soho and burnt his papers. The few people who saw him only agree that he seemed somehow deformed.", listOf("Mr. Hyde", "Hyde")),
                person("Sir Danvers Carew", "Member of Parliament", "Asks Hyde politely for directions at night and is murdered.", "A kind old gentleman with white hair whom Utterson knew. He was killed in October.", listOf("Carew")),
                person("Inspector Newcomen", "Officer at Scotland Yard", "Searches Hyde\u2019s rooms with Utterson and has the bank watched.", "An ambitious policeman who is sure that he will catch Hyde at the bank."),
                person("Dr. Henry Jekyll", "Doctor and client of Mr. Utterson", "Once received the murder weapon as a present from Utterson.", aliases = listOf("Dr. Jekyll", "Jekyll"), appears = false),
            ),
            listOf(
                term("The cane", "object", "A heavy walking stick made of rare wood, a present from Utterson to Jekyll. It broke during the murder, and one half was found in Hyde\u2019s rooms."),
                term("Soho", "place", "The part of London where Hyde rented two rooms with good furniture and good wine. The police found them ransacked."),
                term("The Carew murder", "event", "In October Hyde killed Sir Danvers Carew in the street. A maid watched from her window."),
            ),
            listOf(
                relation("Edward Hyde", "murderer of", "Sir Danvers Carew", "A maid recognised him in the moonlight."),
                relation("Sir Danvers Carew", "known to", "Mr. Utterson", "He carried a letter addressed to him when he died."),
            ),
        ),
        // Chapters behind the position in the demo. Nothing of them may be on any picture
        chapter(4, "LATER Utterson finds that a letter from Hyde is written in Jekyll\u2019s hand.", listOf(person("Mr. Guest", "LATER head clerk", "LATER compares the handwriting"))),
        chapter(5, "LATER Lanyon dies.", listOf(person("Dr. Hastie Lanyon", "LATER", "LATER dies of shock", "LATER dead"))),
        chapter(6, "LATER Jekyll at the window.", emptyList()),
        chapter(7, "LATER Hyde is found dead.", emptyList()),
        chapter(8, "LATER Hyde turns into Jekyll.", listOf(person("Edward Hyde", "LATER Dr. Jekyll himself", "LATER", "LATER the same man as Jekyll"))),
        chapter(9, "LATER Jekyll explains everything.", emptyList(), relations = listOf(relation("Edward Hyde", "LATER the same as", "Dr. Henry Jekyll", "LATER"))),
    )

    fun json(key: String = DemoText.KEY): String =
        JSONObject().put("format", 1).put("key", key).put("textVersion", "v1").put("language", "en").put("madeWith", "claude-code").put("chapters", JSONArray(chapters)).toString()
}
