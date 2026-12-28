package com.syna.assistant.memory

/**
 * Local gate deciding whether a query is likely asking about stored/archive
 * memory before spending a remote Google Drive round trip. Ordinary chat,
 * greetings, weather/device commands and general knowledge stay local.
 */
object MemoryQueryPolicy {
    private val strongCue = Regex(
        "(?i)\\b(?:remember|remembered|memory|memories|recall|archive|archives|" +
            "drive|cloud|backup|restore|dataset|datasets|document|documents|docs|file|files|" +
            "note|notes|milestone|milestones|owner|owners|owned|owns|uploaded|indexed|" +
            "contact|contacts|profile|preference|preferences|address|birthday|favorite|" +
            "deadline|deadlines|meeting|meetings|agenda|decision|decisions)\\b|" +
            "\\b(?:pariyojana|yaad|faisla|nirnay|malik|yojana|kaam|kary|itihas)\\b|" +
            "(?:प्रोजेक्ट|परियोजना|याद|फाइल|दस्तावेज़|नोट|मालिक|निर्णय|योजना|समय सीमा|पसंद|कार्य|टास्क)"
    )
    private val bareStrongCue = Regex(
        "(?i)\\b(?:remember|remembered|memory|memories|recall|archive|archives|" +
            "backup|restore|dataset|datasets|uploaded|indexed|milestone|milestones|" +
            "note|notes|document|documents|docs)\\b|" +
            "(?:याद|फाइल|दस्तावेज़|नोट|इतिहास)"
    )
    private val weakCue = Regex(
        "(?i)\\b(?:my|our|mine|mera|meri|mere|hamara|hamari)\\b|(?:मेरा|मेरी|मेरे|हमारा|हमारी)"
    )
    private val personalMarker = Regex(
        "(?i)\\b(?:my|our|mine|we|us|i|me|mera|meri|mere|hamara|hamari|hum|humne|humein|maine|mujhe)\\b|" +
            "(?:मेरा|मेरी|मेरे|हमारा|हमारी|हम|हमने|मैं|मैंने|मुझे)"
    )
    private val actionCommand = Regex(
        "(?i)^\\s*(?:open|launch|play|turn\\s+(?:on|off)|set|send|call|tap|click|scroll|" +
            "swipe|type|navigate|go\\s+to|start|stop|enable|disable|" +
            "read\\s+(?:the\\s+)?screen|kholo|khol|chalao|chala|bhejo|likho|band\\s+karo|on\\s+karo|off\\s+karo)\\b"
    )
    private val nonMemorySubject = Regex(
        "(?i)\\b(?:battery|wifi|wi-fi|bluetooth|torch|flashlight|volume|brightness|" +
            "storage|space|weather|temperature|temp|forecast|rain|rainy|humidity|" +
            "mausam|barish|baarish|garmi|sardi|hawa|" +
            "camera|screen|app|apps|notification|notifications|" +
            "network|internet|ram|cpu|phone|device|time|date|day|location|gps|alarm|timer|" +
            "music|video|youtube|whatsapp|instagram|chrome|order|flight|train|stock|score|match)\\b|" +
            "(?:मौसम|बारिश|तापमान|बैटरी|वाईफाई|टॉर्च|वॉल्यूम|स्क्रीन|कैमरा|समय|तारीख|दिनांक|दिन|स्थान|अलार्म|टाइमर|संगीत|वीडियो)"
    )
    private val memoryQuestionHint = Regex(
        "(?i)\\b(?:remember|remembered|recall|saved|stored|" +
            "what\\s+did\\s+(?:i|we|you)|what\\s+have\\s+(?:i|we|you)|" +
            "where\\s+did\\s+(?:i|we|you)|where\\s+(?:is|are)\\s+my|where\\s+(?:did|have)\\s+i|" +
            "when\\s+did\\s+(?:i|we|you)|" +
            "find\\s+(?:my|our)|what\\s+do\\s+you\\s+(?:know|remember)|do\\s+you\\s+(?:know|remember)\\s+(?:my|our|about)|" +
            "did\\s+(?:i|we|you)\\s+(?:tell|say|mention|ask|share|discuss|talk|save|store)|" +
            "have\\s+(?:i|we|you)\\s+(?:discussed|talked|mentioned|said|saved|stored|asked|told)|" +
            "what\\s+was\\s+(?:said|decided|discussed)|" +
            "what\\s+happened\\s+(?:to|with|in)\\s+(?:my|our|the\\s+project|the\\s+task))\\b|" +
            "\\b(?:yaad\\s+hai|yaad\\s+karo|yaad\\s+karao|yaad\\s+dilao|" +
            "kya\\s+(?:humne|maine|aapne|tumne)|" +
            "(?:humne|maine|aapne|tumne)(?:\\s+\\S+){0,3}\\s+(?:kya|kab|kahan|kis\\s+ko|kisko)|" +
            "kahan\\s+(?:save|store|rakha|rakhi|likha)|kab\\s+(?:kaha|bataya|bola|discuss)|" +
            "kya\\s+(?:maine|humne)\\s+(?:pehle|kabhi)?\\s*(?:kaha|bataya|bola|discuss|save|store))\\b|" +
            "(?:याद\\s+है|याद\\s+करो|याद\\s+दिलाओ|क्या\\s+(?:हमने|मैंने|आपने)|(?:हमने|मैंने|आपने).{0,40}(?:कहा|बताया|कहाँ|कब|चर्चा|सहेजा|बात|किया|की)|कब\\s+(?:कहा|बताया)|कहाँ\\s+(?:सेव|सहेजा|रखा))"
    )
    private val recollectionOrPastQuestion = Regex(
        "(?i)\\b(?:what\\s+did|what\\s+have|did\\s+(?:i|we|you)|have\\s+(?:i|we|you)|" +
            "where\\s+did|when\\s+did|who\\s+did|kya\\s+(?:humne|maine|aapne)|" +
            "(?:humne|maine|aapne|tumne)(?:\\s+\\S+){0,3}\\s+(?:kya|kab|kahan|kis\\s+ko|kisko)|" +
            "kab\\s+(?:kaha|bataya|discuss)|" +
            "kya\\s+hua|kya\\s+kiya|kya\\s+tha|kya\\s+thi|kya\\s+hua\\s+tha|" +
            "baat\\s+ki\\s+thi|kaha\\s+tha|kahi\\s+thi|bola\\s+tha|bataya\\s+tha|" +
            "discussed|talked|mentioned|asked|worked\\s+on|decided|happened)\\b|" +
            "(?:क्या\\s+(?:हमने|मैंने|आपने)|(?:हमने|मैंने|आपने).{0,40}(?:क्या|कब|कहाँ)|" +
            "क्या\\s+हुआ|क्या\\s+किया|क्या\\s+था|क्या\\s+थी|" +
            "बात\\s+की|कहा\\s+था|कही\\s+थी|बोला\\s+था|बताया\\s+था|चर्चा\\s+की)"
    )
    private val historyReferenceCue = Regex(
        "(?i)\\b(?:history|historical|past|previous|previously|earlier|before|ago|recently|recent|" +
            "used\\s+to|back\\s+then|that\\s+time|last\\s+(?:time|session|conversation)|" +
            "pichh?l[ei]?|pehle|purana|purani|purane|itihas|pichhli\\s+baar|pichle\\s+baar)\\b|" +
            "(?:इतिहास|पिछल|पहले|पुरान|पिछली\\s+बार)"
    )
    private val pastActionCue = Regex(
        "(?i)\\b(?:discuss(?:ed|ion)?|talk(?:ed)?|spoke|said|told|asked|worked|happened|decided|saved|stored|" +
            "mentioned|shared|kaha|kahi|bataya|bola|baat\\s+ki|baat\\s+hui|kya\\s+hua|kiya\\s+tha|hua\\s+tha|" +
            "kiya|hui|hua|nahi|nhi)\\b|" +
            "(?:चर्चा|बात\\s+की|कहा|बताया|बोला|हुआ|किया|थी|था)"
    )
    private val relativeDateCue = Regex(
        "(?i)\\b(?:yesterday|today|tonight|last\\s+night|this\\s+(?:week|month|year)|" +
            "last\\s+(?:week|month|year)|next\\s+(?:week|month|year)|past\\s+(?:week|month|year)|" +
            "aaj|kal|parso|pichh?l[ei]\\s+(?:hafte?|mahin[ae]|saal|sal)|" +
            "is\\s+(?:hafte?|mahin[ae]|saal|sal)|agle\\s+(?:hafte?|mahin[ae]|saal|sal))\\b|" +
            "(?:आज|कल|परसों|पिछल(?:े|ी)\\s+(?:हफ्ते?|सप्ताह|महीन(?:े|ा)|साल|वर्ष)|इस\\s+(?:हफ्ते?|महीने|साल))"
    )
    private val socialOnly = Regex(
        "(?i)^\\s*(?:hi+|hey+|hello+|yo|namaste|namaskar|namaskaram|greetings|" +
            "good\\s+(?:morning|afternoon|evening|day)|thanks?|thank\\s+you|dhanyavad|shukriya|" +
            "how\\s+are\\s+you|how\\s+is\\s+it\\s+going|kaise\\s+ho|kaisi\\s+ho|kya\\s+haal\\s+hai|" +
            "bye|goodbye|good\\s+night|see\\s+you|take\\s+care|alvida|ok|okay|cool|great|" +
            "नमस्ते|नमस्कार|हैलो|धन्यवाद|शुक्रिया|अलविदा)(?:\\s+(?:syna|ji|sir|madam|aap|yaar|dost|friend|there))?[\\s!,.?]*$"
    )

    private fun hasCalendarDate(date: String): Boolean {
        val d = date.lowercase()
        if (d in setOf("today", "tomorrow", "yesterday", "tonight", "aaj", "kal", "parso", "pehle", "आज", "कल", "परसों", "पहले")) return false
        return Regex("\\d").containsMatchIn(d) ||
            Regex("(?i)(?:jan|feb|mar|apr|may|jun|jul|aug|sep|sept|oct|nov|dec)").containsMatchIn(d) ||
            Regex("(?:जनवरी|फरवरी|मार्च|अप्रैल|मई|जून|जुलाई|अगस्त|सितंबर|अक्टूबर|नवंबर|दिसंबर)").containsMatchIn(d)
    }

    fun shouldQueryDriveArchive(query: String): Boolean {
        val clean = query.trim()
        if (clean.isBlank()) return false
        val profile = QueryUnderstanding.analyze(clean)
        if (profile.terms.isEmpty()) return false
        val lower = clean.lowercase()
        val memoryQuestion = memoryQuestionHint.containsMatchIn(lower)
        val recallPast = recollectionOrPastQuestion.containsMatchIn(lower)
        val pastAction = pastActionCue.containsMatchIn(lower)
        val relative = relativeDateCue.containsMatchIn(lower)
        val historyRef = historyReferenceCue.containsMatchIn(lower)
        val personal = personalMarker.containsMatchIn(lower)
        val projectTask = Regex("(?i)\\b(?:project|projects|task|tasks|todo|todos|kaam|kary|pariyojana|workspace)\\b|(?:प्रोजेक्ट|परियोजना|कार्य|टास्क)").containsMatchIn(lower)
        val calendarDate = profile.dates.any(::hasCalendarDate)
        val strong = strongCue.containsMatchIn(lower)
        val deviceOrTool = nonMemorySubject.containsMatchIn(lower)
        val isAction = actionCommand.containsMatchIn(lower)
        val bareStrong = bareStrongCue.containsMatchIn(lower)
        val memoryContext = personal || historyRef || relative || projectTask || calendarDate || strong
        val explicitMemory = memoryQuestion || (recallPast && memoryContext) ||
            (strong && (Regex("(?i)\\b(?:remember|recall|memory|memories|archive|archives|saved|stored|notes?|documents?|docs?)\\b|(?:याद|फाइल|दस्तावेज़|नोट)").containsMatchIn(lower)))

        // Greetings and pure social phrases never schedule a Drive scan.
        if (socialOnly.matches(clean) && !memoryQuestion && !recallPast && !historyRef) return false
        if (isAction && !memoryQuestion && !recallPast) return false
        // Weather, device, clock and tool queries stay local unless the user explicitly
        // asks to recall stored memory (for example "what did I say about my battery").
        if (deviceOrTool && !explicitMemory) return false

        if (memoryQuestion) return true
        // Recollection/past phrasing needs a personal, historical, relative-date,
        // project/task or stored-memory anchor so ordinary knowledge questions such as
        // "what happened in World War 2" stay local.
        if (recallPast && memoryContext) return true
        if (calendarDate) return true
        // A past/history question needs a historical cue plus a past action, relative
        // date, or personal/project/task context so general knowledge ("history of
        // France") does not trigger remote memory retrieval.
        if (historyRef && (pastAction || relative || personal || projectTask)) return true
        if (relative && (pastAction || projectTask || memoryQuestion || recallPast)) return true
        if (historyRef && pastAction && (personal || projectTask)) return true
        if (bareStrong) return true
        if (strong && (personal || projectTask || historyRef || relative || calendarDate)) return true
        if (!weakCue.containsMatchIn(lower)) return false
        return profile.terms.any { it !in genericTerms }
    }

    private val genericTerms = setOf(
        "the", "and", "for", "with", "what", "when", "where", "which", "who", "how", "why",
        "this", "that", "these", "those", "from", "about", "please", "tell", "show", "find",
        "search", "memory", "remember", "could", "would", "should", "have", "has", "had",
        "you", "your", "are", "was", "were", "will", "can", "not", "but", "all", "any"
    )
}
