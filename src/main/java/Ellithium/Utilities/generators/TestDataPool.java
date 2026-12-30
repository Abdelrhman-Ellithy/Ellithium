package Ellithium.Utilities.generators;

/**
 * Word lists of {@link TestDataGenerator}. Plain constants, so no file is read and no library is needed.
 * Names are common given and family names, companies and products are invented, books are in the public domain.
 */
final class TestDataPool {

    private TestDataPool() {}

    /** A US city with its state and the first three digits of its ZIP codes, so that generated addresses fit together. */
    record Place(String city, String state, String stateCode, String zipPrefix) {}

    static final String[] FIRST_NAMES = {
            "Aaron", "Adam", "Alan", "Alice", "Alicia", "Amanda", "Amelia", "Amy", "Andrea", "Andrew", "Angela", "Anna", "Anthony", "Arthur",
            "Ashley", "Audrey", "Barbara", "Benjamin", "Beth", "Brandon", "Brian", "Bruce", "Caleb", "Cameron", "Carl", "Carla", "Carmen",
            "Caroline", "Catherine", "Charles", "Charlotte", "Chloe", "Christina", "Christopher", "Claire", "Colin", "Connor", "Craig", "Cynthia",
            "Daniel", "Danielle", "David", "Deborah", "Dennis", "Diana", "Dominic", "Donna", "Douglas", "Dylan", "Edward", "Eleanor", "Elena",
            "Elizabeth", "Ella", "Emily", "Emma", "Eric", "Erin", "Ethan", "Eva", "Evan", "Felix", "Fiona", "Frances", "Frank", "Gabriel",
            "Gary", "George", "Gerald", "Grace", "Grant", "Gregory", "Hannah", "Harold", "Heather", "Helen", "Henry", "Holly", "Ian", "Irene",
            "Isaac", "Isabel", "Jack", "Jacob", "James", "Janet", "Jason", "Jennifer", "Jeremy", "Jessica", "Joan", "John", "Jonathan",
            "Joseph", "Joshua", "Joyce", "Julia", "Julian", "Justin", "Karen", "Katherine", "Keith", "Kelly", "Kenneth", "Kevin", "Kimberly",
            "Kyle", "Laura", "Lauren", "Leah", "Leo", "Leonard", "Liam", "Lily", "Linda", "Lisa", "Logan", "Louis", "Lucas", "Lucy", "Luke",
            "Madison", "Marcus", "Margaret", "Maria", "Marie", "Mark", "Martin", "Mary", "Mason", "Matthew", "Megan", "Melissa", "Mia",
            "Michael", "Michelle", "Miles", "Monica", "Nancy", "Naomi", "Natalie", "Nathan", "Nicholas", "Nicole", "Noah", "Nora", "Oliver",
            "Olivia", "Oscar", "Owen", "Pamela", "Patricia", "Patrick", "Paul", "Paula", "Peter", "Philip", "Rachel", "Ralph", "Raymond",
            "Rebecca", "Richard", "Robert", "Robin", "Roger", "Ronald", "Rose", "Russell", "Ruth", "Ryan", "Samantha", "Samuel", "Sandra",
            "Sara", "Scott", "Sean", "Sharon", "Simon", "Sophia", "Stella", "Stephanie", "Stephen", "Steven", "Susan", "Sylvia", "Teresa",
            "Theodore", "Thomas", "Timothy", "Tina", "Tyler", "Vanessa", "Victor", "Victoria", "Vincent", "Virginia", "Walter", "Wendy",
            "William", "Zachary", "Zoe"};

    static final String[] LAST_NAMES = {
            "Abbott", "Adams", "Alexander", "Allen", "Anderson", "Andrews", "Armstrong", "Bailey", "Baker", "Barnes", "Bell", "Bennett", "Berry",
            "Bishop", "Black", "Boyd", "Bradley", "Brooks", "Brown", "Bryant", "Burke", "Burns", "Butler", "Campbell", "Carpenter", "Carroll",
            "Carter", "Chapman", "Clark", "Cole", "Coleman", "Collins", "Cook", "Cooper", "Cox", "Crawford", "Cruz", "Cunningham", "Davidson",
            "Davis", "Dean", "Diaz", "Dixon", "Douglas", "Duncan", "Dunn", "Edwards", "Elliott", "Ellis", "Evans", "Ferguson", "Fields",
            "Fisher", "Fleming", "Ford", "Foster", "Fox", "Freeman", "Garcia", "Gardner", "Gibson", "Gilbert", "Gomez", "Gordon", "Graham",
            "Grant", "Gray", "Green", "Griffin", "Hall", "Hamilton", "Hansen", "Harper", "Harris", "Harrison", "Hart", "Harvey", "Hawkins",
            "Hayes", "Henderson", "Henry", "Hicks", "Hill", "Holmes", "Howard", "Hudson", "Hughes", "Hunt", "Hunter", "Jackson", "James",
            "Jenkins", "Johnson", "Jones", "Jordan", "Kelley", "Kennedy", "King", "Knight", "Larson", "Lawrence", "Lawson", "Lee", "Lewis",
            "Long", "Lopez", "Lynch", "Marshall", "Martin", "Mason", "Matthews", "McDonald", "Meyer", "Miller", "Mills", "Mitchell",
            "Montgomery", "Moore", "Morgan", "Morris", "Murphy", "Murray", "Myers", "Nelson", "Newman", "Nguyen", "Nichols", "Olson", "Ortiz",
            "Owens", "Palmer", "Parker", "Patterson", "Payne", "Perez", "Perkins", "Perry", "Peters", "Phillips", "Pierce", "Porter", "Powell",
            "Price", "Ramirez", "Ray", "Reed", "Reynolds", "Rice", "Richardson", "Riley", "Rivera", "Roberts", "Robinson", "Rodriguez",
            "Rogers", "Ross", "Russell", "Ryan", "Sanders", "Schmidt", "Scott", "Shaw", "Simmons", "Simpson", "Smith", "Snyder", "Spencer",
            "Stephens", "Stevens", "Stewart", "Stone", "Sullivan", "Taylor", "Thomas", "Thompson", "Torres", "Tucker", "Turner", "Wagner",
            "Walker", "Wallace", "Ward", "Warren", "Washington", "Watkins", "Watson", "Weaver", "Webb", "Wells", "West", "Wheeler", "White",
            "Williams", "Wilson", "Wood", "Woods", "Wright", "Young"};

    static final String[] ARABIC_FIRST_NAMES = {
            "\u0623\u062d\u0645\u062f", "\u0645\u062d\u0645\u062f", "\u0639\u0644\u064a", "\u0639\u0645\u0631", "\u064a\u0648\u0633\u0641",
            "\u0625\u0628\u0631\u0627\u0647\u064a\u0645", "\u062e\u0627\u0644\u062f", "\u062d\u0633\u0646", "\u0645\u0635\u0637\u0641\u0649",
            "\u0639\u0628\u062f\u0627\u0644\u0631\u062d\u0645\u0646", "\u0633\u0627\u0631\u0629", "\u0645\u0631\u064a\u0645", "\u0641\u0627\u0637\u0645\u0629",
            "\u0646\u0648\u0631", "\u0647\u062f\u0649", "\u0644\u064a\u0644\u0649", "\u0623\u0645\u064a\u0646\u0629", "\u0632\u064a\u0646\u0628"};

    static final String[] ARABIC_LAST_NAMES = {
            "\u0627\u0644\u0633\u064a\u062f", "\u062d\u0633\u064a\u0646", "\u0639\u0628\u062f\u0627\u0644\u0644\u0647", "\u0627\u0644\u0634\u0631\u064a\u0641",
            "\u0641\u0627\u0631\u0648\u0642", "\u0645\u0646\u0635\u0648\u0631", "\u0633\u0644\u064a\u0645\u0627\u0646", "\u0627\u0644\u0646\u062c\u0627\u0631",
            "\u0627\u0644\u0645\u0635\u0631\u064a", "\u062d\u0645\u062f\u0627\u0646", "\u0643\u0627\u0645\u0644", "\u0631\u0645\u0636\u0627\u0646"};

    static final Place[] PLACES = {
            new Place("Phoenix", "Arizona", "AZ", "850"), new Place("Tucson", "Arizona", "AZ", "857"), new Place("Little Rock", "Arkansas", "AR", "722"),
            new Place("Los Angeles", "California", "CA", "900"), new Place("San Diego", "California", "CA", "921"), new Place("San Francisco", "California", "CA", "941"),
            new Place("Sacramento", "California", "CA", "958"), new Place("Denver", "Colorado", "CO", "802"), new Place("Hartford", "Connecticut", "CT", "061"),
            new Place("Miami", "Florida", "FL", "331"), new Place("Orlando", "Florida", "FL", "328"), new Place("Tampa", "Florida", "FL", "336"),
            new Place("Atlanta", "Georgia", "GA", "303"), new Place("Honolulu", "Hawaii", "HI", "968"), new Place("Boise", "Idaho", "ID", "837"),
            new Place("Chicago", "Illinois", "IL", "606"), new Place("Indianapolis", "Indiana", "IN", "462"), new Place("Des Moines", "Iowa", "IA", "503"),
            new Place("Wichita", "Kansas", "KS", "672"), new Place("Louisville", "Kentucky", "KY", "402"), new Place("New Orleans", "Louisiana", "LA", "701"),
            new Place("Baltimore", "Maryland", "MD", "212"), new Place("Boston", "Massachusetts", "MA", "021"), new Place("Detroit", "Michigan", "MI", "482"),
            new Place("Minneapolis", "Minnesota", "MN", "554"), new Place("Kansas City", "Missouri", "MO", "641"), new Place("Omaha", "Nebraska", "NE", "681"),
            new Place("Las Vegas", "Nevada", "NV", "891"), new Place("Newark", "New Jersey", "NJ", "071"), new Place("Albuquerque", "New Mexico", "NM", "871"),
            new Place("New York", "New York", "NY", "100"), new Place("Buffalo", "New York", "NY", "142"), new Place("Charlotte", "North Carolina", "NC", "282"),
            new Place("Raleigh", "North Carolina", "NC", "276"), new Place("Columbus", "Ohio", "OH", "432"), new Place("Cleveland", "Ohio", "OH", "441"),
            new Place("Oklahoma City", "Oklahoma", "OK", "731"), new Place("Portland", "Oregon", "OR", "972"), new Place("Philadelphia", "Pennsylvania", "PA", "191"),
            new Place("Pittsburgh", "Pennsylvania", "PA", "152"), new Place("Providence", "Rhode Island", "RI", "029"), new Place("Memphis", "Tennessee", "TN", "381"),
            new Place("Nashville", "Tennessee", "TN", "372"), new Place("Houston", "Texas", "TX", "770"), new Place("Dallas", "Texas", "TX", "752"),
            new Place("Austin", "Texas", "TX", "787"), new Place("Salt Lake City", "Utah", "UT", "841"), new Place("Richmond", "Virginia", "VA", "232"),
            new Place("Seattle", "Washington", "WA", "981"), new Place("Milwaukee", "Wisconsin", "WI", "532")};

    static final String[] AREA_CODES = {
            "201", "202", "205", "206", "210", "212", "213", "214", "216", "303", "304", "305", "307", "310", "312", "313", "314", "317", "319", "401",
            "402", "404", "405", "406", "407", "408", "410", "412", "414", "415", "502", "503", "504", "505", "508", "510", "512", "513", "515", "601",
            "602", "603", "605", "608", "612", "614", "615", "617", "619", "701", "702", "704", "713", "714", "716", "717", "718", "801", "802", "803",
            "804", "808", "813", "816", "817", "901", "904", "907", "913", "914", "918", "919"};

    static final String[] STREET_NAMES = {
            "Maple", "Oak", "Cedar", "Pine", "Elm", "Walnut", "Willow", "Birch", "Chestnut", "Magnolia", "Lake", "River", "Hill", "Park", "Spring",
            "Sunset", "Meadow", "Forest", "Garden", "Orchard", "Highland", "Valley", "Harbor", "Bridge", "Church", "Mill", "Station", "Market",
            "Franklin", "Lincoln", "Madison", "Jefferson", "Monroe", "Jackson", "Clinton", "Union", "Liberty", "Prospect", "Summit", "Canyon"};
    static final String[] STREET_TYPES = {"Street", "Avenue", "Road", "Lane", "Drive", "Court", "Boulevard", "Place", "Way", "Terrace"};

    static final String[] TIME_ZONES = {
            "Africa/Cairo", "Africa/Casablanca", "Africa/Johannesburg", "Africa/Lagos", "Africa/Nairobi", "America/Anchorage", "America/Argentina/Buenos_Aires",
            "America/Bogota", "America/Chicago", "America/Denver", "America/Halifax", "America/Lima", "America/Los_Angeles", "America/Mexico_City",
            "America/New_York", "America/Sao_Paulo", "America/Toronto", "Asia/Bangkok", "Asia/Dhaka", "Asia/Dubai", "Asia/Hong_Kong", "Asia/Jakarta",
            "Asia/Karachi", "Asia/Kolkata", "Asia/Kuwait", "Asia/Manila", "Asia/Qatar", "Asia/Riyadh", "Asia/Seoul", "Asia/Shanghai", "Asia/Singapore",
            "Asia/Tokyo", "Atlantic/Reykjavik", "Australia/Perth", "Australia/Sydney", "Europe/Amsterdam", "Europe/Athens", "Europe/Berlin",
            "Europe/Istanbul", "Europe/Lisbon", "Europe/London", "Europe/Madrid", "Europe/Paris", "Europe/Rome", "Europe/Stockholm", "Pacific/Auckland",
            "Pacific/Honolulu"};

    static final String[] COMPANY_WORDS = {
            "Bluefield", "Brightwater", "Cedarline", "Clearpath", "Copperleaf", "Eastgate", "Evergate", "Fairmont", "Goldcrest", "Greenhaven",
            "Hilltop", "Ironbridge", "Keystone", "Lakeshore", "Northwind", "Oakridge", "Pinecrest", "Quickstep", "Redwood", "Riverbend",
            "Silverline", "Stonebrook", "Summitview", "Sunfield", "Tidewater", "Westbrook", "Whitestone", "Wildflower", "Windmere", "Woodland"};
    static final String[] COMPANY_SUFFIXES = {"Inc", "LLC", "Group", "Ltd", "Partners", "Holdings", "Systems", "Solutions"};
    static final String[] INDUSTRIES = {
            "Accounting", "Agriculture", "Automotive", "Banking", "Biotechnology", "Construction", "Consumer Goods", "Education", "Electronics",
            "Energy", "Entertainment", "Fashion", "Food Production", "Healthcare", "Hospitality", "Human Resources", "Information Technology",
            "Insurance", "Legal Services", "Logistics", "Manufacturing", "Marketing", "Mining", "Pharmaceuticals", "Publishing", "Real Estate",
            "Retail", "Telecommunications", "Tourism", "Utilities"};
    static final String[] PHRASE_ADJECTIVES = {
            "Adaptive", "Balanced", "Centralized", "Configurable", "Customizable", "Distributed", "Extended", "Focused", "Integrated", "Managed",
            "Modular", "Open", "Persistent", "Reactive", "Reliable", "Scalable", "Secure", "Seamless", "Synchronized", "Versatile"};
    static final String[] PHRASE_DESCRIPTORS = {
            "24-hour", "asynchronous", "client-driven", "context-aware", "cross-team", "data-driven", "event-based", "fault-tolerant", "global",
            "high-level", "local", "mobile", "multi-state", "next-generation", "real-time", "regional", "responsive", "stable", "transparent", "user-facing"};
    static final String[] PHRASE_NOUNS = {
            "analyzer", "application", "approach", "architecture", "archive", "benchmark", "dashboard", "framework", "gateway", "interface",
            "knowledge base", "monitoring", "network", "platform", "portal", "process", "service desk", "strategy", "toolset", "workflow"};
    static final String[] JOB_LEVELS = {"Junior", "Senior", "Lead", "Principal", "Regional", "Assistant", "Chief", "Associate"};
    static final String[] JOB_FIELDS = {
            "Accounting", "Banking", "Construction", "Design", "Education", "Engineering", "Finance", "Healthcare", "Legal", "Logistics", "Marketing",
            "Operations", "Quality", "Research", "Sales", "Security", "Support", "Technology", "Testing", "Training"};
    static final String[] JOB_ROLES = {
            "Administrator", "Analyst", "Architect", "Assistant", "Consultant", "Coordinator", "Designer", "Director", "Engineer", "Manager",
            "Officer", "Planner", "Representative", "Specialist", "Supervisor", "Technician"};

    static final String[] MEDICINES = {
            "Acetaminophen", "Acyclovir", "Albuterol", "Allopurinol", "Amlodipine", "Amoxicillin", "Aspirin", "Atenolol", "Atorvastatin", "Azithromycin",
            "Cefalexin", "Cetirizine", "Ciprofloxacin", "Clopidogrel", "Diclofenac", "Doxycycline", "Esomeprazole", "Famotidine", "Fluconazole",
            "Furosemide", "Gabapentin", "Ibuprofen", "Insulin Glargine", "Levothyroxine", "Lisinopril", "Loratadine", "Losartan", "Metformin",
            "Metoprolol", "Montelukast", "Naproxen", "Omeprazole", "Pantoprazole", "Prednisone", "Ranitidine", "Salbutamol", "Simvastatin", "Warfarin"};
    static final String[] DEGREES = {"Associate Degree", "Bachelor of Arts", "Bachelor of Science", "Master of Arts", "Master of Science", "Doctor of Philosophy"};
    static final String[] DEGREE_FIELDS = {
            "Accounting", "Architecture", "Biology", "Business Administration", "Chemistry", "Civil Engineering", "Computer Science", "Economics",
            "Education", "Electrical Engineering", "English Literature", "Finance", "Geography", "History", "Information Systems", "Law", "Linguistics",
            "Mathematics", "Mechanical Engineering", "Nursing", "Pharmacy", "Philosophy", "Physics", "Psychology", "Sociology", "Statistics"};

    static final String[] ANIMALS = {
            "alligator", "ant", "bat", "bear", "beaver", "bee", "bison", "butterfly", "camel", "cat", "cheetah", "chicken", "cow", "crab", "crocodile",
            "deer", "dog", "dolphin", "duck", "eagle", "elephant", "falcon", "fox", "frog", "giraffe", "goat", "goose", "gorilla", "hamster", "hawk",
            "hedgehog", "horse", "kangaroo", "koala", "leopard", "lion", "llama", "monkey", "moose", "octopus", "otter", "owl", "panda", "parrot",
            "penguin", "rabbit", "raccoon", "seal", "shark", "sheep", "sparrow", "squirrel", "swan", "tiger", "turtle", "whale", "wolf", "zebra"};
    static final String[] COLORS = {
            "amber", "azure", "beige", "black", "blue", "bronze", "brown", "coral", "crimson", "cyan", "fuchsia", "gold", "gray", "green", "indigo",
            "ivory", "khaki", "lavender", "lime", "magenta", "maroon", "mint", "navy", "olive", "orange", "orchid", "pink", "plum", "purple", "red",
            "salmon", "silver", "tan", "teal", "turquoise", "violet", "white", "yellow"};
    static final String[] BOOKS = {
            "A Christmas Carol", "A Tale of Two Cities", "Alice's Adventures in Wonderland", "Anna Karenina", "Around the World in Eighty Days",
            "Crime and Punishment", "David Copperfield", "Don Quixote", "Dracula", "Emma", "Frankenstein", "Great Expectations", "Gulliver's Travels",
            "Jane Eyre", "Kidnapped", "Les Miserables", "Little Women", "Middlemarch", "Moby-Dick", "Oliver Twist", "Pride and Prejudice",
            "Robinson Crusoe", "Sense and Sensibility", "The Adventures of Tom Sawyer", "The Call of the Wild", "The Count of Monte Cristo",
            "The Hound of the Baskervilles", "The Jungle Book", "The Odyssey", "The Picture of Dorian Gray", "The Secret Garden", "The Time Machine",
            "The War of the Worlds", "Treasure Island", "Twenty Thousand Leagues Under the Sea", "War and Peace", "White Fang", "Wuthering Heights"};
    static final String[] PROVERBS = {
            "A journey of a thousand miles begins with a single step.", "A stitch in time saves nine.", "Actions speak louder than words.",
            "All that glitters is not gold.", "Better late than never.", "Don't count your chickens before they hatch.",
            "Don't put all your eggs in one basket.", "Every cloud has a silver lining.", "Fortune favors the bold.", "Haste makes waste.",
            "Honesty is the best policy.", "Knowledge is power.", "Look before you leap.", "Many hands make light work.",
            "Measure twice, cut once.", "Necessity is the mother of invention.", "Practice makes perfect.", "Rome wasn't built in a day.",
            "Slow and steady wins the race.", "The early bird catches the worm.", "The pen is mightier than the sword.",
            "Two heads are better than one.", "When in Rome, do as the Romans do.", "Where there's a will, there's a way."};
    static final String[] FUNNY_NAMES = {
            "Al Dente", "Anna Graham", "Barb Dwyer", "Bill Board", "Chris P. Bacon", "Cliff Hanger", "Crystal Ball", "Dee Bugger", "Doug Graves",
            "Ella Vader", "Gene Poole", "Hazel Nutt", "Holly Wood", "Jack Pott", "Justin Time", "Ken Dahl", "Lou Pole", "Mark Down", "Miles A. Head",
            "Neil Down", "Norma Lee", "Olive Branch", "Paige Turner", "Pat Tern", "Pete Moss", "Rhoda Book", "Robin Banks", "Rusty Nail",
            "Sandy Beach", "Sue Permann", "Tim Burr", "Warren Peace", "Will Power"};
    static final String[] LOREM = {
            "lorem", "ipsum", "dolor", "sit", "amet", "consectetur", "adipiscing", "elit", "sed", "do", "eiusmod", "tempor", "incididunt", "ut", "labore",
            "et", "dolore", "magna", "aliqua", "enim", "ad", "minim", "veniam", "quis", "nostrud", "exercitation", "ullamco", "laboris", "nisi", "aliquip",
            "ex", "ea", "commodo", "consequat", "duis", "aute", "irure", "in", "reprehenderit", "voluptate", "velit", "esse", "cillum", "eu", "fugiat",
            "nulla", "pariatur", "excepteur", "sint", "occaecat", "cupidatat", "non", "proident", "sunt", "culpa", "qui", "officia", "deserunt",
            "mollit", "anim", "id", "est", "laborum"};

    static final String[] PRODUCT_ADJECTIVES = {
            "Compact", "Durable", "Elegant", "Ergonomic", "Fantastic", "Gorgeous", "Handmade", "Heavy-Duty", "Incredible", "Lightweight", "Portable",
            "Practical", "Premium", "Refined", "Rustic", "Sleek", "Small", "Smart", "Sturdy", "Wireless"};
    static final String[] MATERIALS = {
            "Aluminum", "Bamboo", "Bronze", "Canvas", "Ceramic", "Concrete", "Copper", "Cotton", "Glass", "Granite", "Leather", "Linen", "Marble",
            "Paper", "Plastic", "Rubber", "Silk", "Steel", "Wood", "Wool"};
    static final String[] PRODUCTS = {
            "Backpack", "Bag", "Bench", "Bottle", "Bowl", "Chair", "Clock", "Coat", "Gloves", "Hat", "Headphones", "Jacket", "Keyboard", "Knife", "Lamp",
            "Mug", "Notebook", "Pants", "Plate", "Shelf", "Shirt", "Shoes", "Speaker", "Table", "Towel", "Umbrella", "Wallet", "Watch"};
    static final String[] DEPARTMENTS = {
            "Automotive", "Baby", "Beauty", "Books", "Clothing", "Computers", "Electronics", "Games", "Garden", "Grocery", "Health", "Home", "Industrial",
            "Jewelry", "Kids", "Movies", "Music", "Outdoors", "Pets", "Shoes", "Sports", "Tools", "Toys"};

    /** Bank account layouts by country: N is a digit and A is an upper-case letter after the country code and the two check digits. */
    static final String[][] IBAN_LAYOUTS = {
            {"AE", "NNNNNNNNNNNNNNNNNNN"}, {"AT", "NNNNNNNNNNNNNNNN"}, {"BE", "NNNNNNNNNNNN"}, {"CH", "NNNNNNNNNNNNNNNNN"},
            {"DE", "NNNNNNNNNNNNNNNNNN"}, {"DK", "NNNNNNNNNNNNNN"}, {"EG", "NNNNNNNNNNNNNNNNNNNNNNNNN"}, {"ES", "NNNNNNNNNNNNNNNNNNNN"},
            {"GB", "AAAANNNNNNNNNNNNNN"}, {"IE", "AAAANNNNNNNNNNNNNN"}, {"JO", "AAAANNNNNNNNNNNNNNNNNNNNNN"}, {"KW", "AAAANNNNNNNNNNNNNNNNNNNNNN"},
            {"NL", "AAAANNNNNNNNNN"}, {"NO", "NNNNNNNNNNN"}, {"PT", "NNNNNNNNNNNNNNNNNNNNN"}, {"QA", "AAAANNNNNNNNNNNNNNNNNNNNN"},
            {"SA", "NNNNNNNNNNNNNNNNNNNN"}, {"SE", "NNNNNNNNNNNNNNNNNNNN"}};

    static final String[] USER_AGENTS = {
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36",
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.0 Safari/605.1.15",
            "Mozilla/5.0 (X11; Linux x86_64; rv:140.0) Gecko/20100101 Firefox/140.0",
            "Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.0 Mobile/15E148 Safari/604.1",
            "Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Mobile Safari/537.36"};
}
