"""
TEST / DOCS ONLY: the invented library behind the README and site screenshots (tools/screenshots/README.md).

Every title, person, user and server here is made up; the artwork is generated (ART.md). Nothing refers to a real
film, show, person or account. mockplex.py turns this into Plex, Seerr and Tautulli replies.
"""
import os

# The mock sync stack's plex.tv (service/sync/test/helpers/plexmock.js) knows this token and server, so the TV can
# host and join rooms on it: alice owns server ...0a01, carol has it shared.
TOKEN = "alice-token-0001"
MACHINE = "0000000000000000000000000000000000000a01"
SERVER_NAME = "Alice's Plex"
USER = {"id": 1001, "uuid": "00000000000000a1", "username": "alice", "title": "Alice"}

NOW = 1796083200  # 2026-12-01, fixed so "added" order and history times never change

PEOPLE = {
    1: ("Mara Ellison", "person-1"),
    2: ("Tomas Reyner", "person-2"),
    3: ("Lin Aoki", "person-3"),
    4: ("Desmond Hale", "person-4"),
    5: ("Hana Mori", "person-5"),
    6: ("Callum Byrne", "person-6"),
    7: ("Priya Natarajan", "person-7"),
    8: ("Mateo Varga", "person-8"),
    9: ("Elsie Brandt", "person-9"),
    10: ("Walter Quill", "person-10"),
}
DIRECTORS = ["Ines Calder", "Rowan Teague", "Odile Marchetti", "Felix Arden", "Sanna Holm"]


def _m(rk, slug, title, year, genres, mins, rating, crating, tagline, summary, cast, director, added_days,
       offset_pct=0, watched=False, uhd=False, collection=None):
    return dict(ratingKey=str(rk), slug=slug, title=title, year=year, genres=genres, duration=mins * 60000,
                rating=rating, contentRating=crating, tagline=tagline, summary=summary, cast=cast,
                director=director, addedAt=NOW - added_days * 86400, viewOffset=int(mins * 60000 * offset_pct),
                viewCount=1 if watched else 0, uhd=uhd, collection=collection)


# cast: (person id, role)
MOVIES = [
    _m(101, "velvet-static", "Velvet Static", 2025, ["Thriller", "Mystery"], 112, 8.1, "R",
       "Some frequencies were never meant to be found.",
       "A late-night radio host picks up a broadcast from a station that closed thirty years ago, and the voice on it "
       "knows her name. Over one rain-soaked week she follows the signal across a city that would rather forget.",
       [(3, "June Halloway"), (8, "Detective Ruiz"), (2, "Abe Marlow"), (9, "Tess"), (10, "The Voice")], 0, 2,
       offset_pct=0.41, uhd=True),
    _m(102, "iron-sparrow", "The Iron Sparrow", 2024, ["Action", "Adventure"], 124, 7.6, "PG-13",
       "One plane. One pass. No way back.",
       "A grounded bush pilot takes one last charter over the mountains: a stranger, a sealed crate and a storm that "
       "closes every way home. Above the clouds, the crate turns out to be the least of her problems.",
       [(1, "Captain Nell Ward"), (4, "Ezra Kole"), (6, "Rook"), (2, "Harlan Pike")], 1, 5, offset_pct=0.68,
       collection="The Iron Sparrow"),
    _m(103, "northern-lights", "Northern Lights", 2023, ["Drama"], 108, 8.4, "PG",
       "The longest night is the brightest.",
       "A widowed astronomer moves to a cabin above the Arctic Circle to finish her late husband's star catalogue, "
       "and finds she is not the only one waiting for the sky to clear.",
       [(5, "Dr. Ingrid Sol"), (6, "Aksel"), (9, "Freya"), (10, "Old Bjorn")], 2, 9, watched=True),
    _m(104, "the-ninth-tide", "The Ninth Tide", 2025, ["Adventure", "Thriller"], 119, 7.3, "PG-13",
       "Every wreck keeps a secret.",
       "Salvage divers chasing a legendary wreck off a stormy coast find the ship exactly where no chart says it "
       "should be, and exactly as it was the night it sank.",
       [(4, "Silas Grey"), (3, "Mei Tanaka"), (8, "Diego Fuentes"), (1, "Captain Rhea Moss")], 3, 1, uhd=True),
    _m(105, "ember-crown", "Ember Crown", 2024, ["Fantasy", "Action"], 141, 7.9, "PG-13",
       "Kingdoms burn. Legends rise.",
       "When the last dragon-forged crown is stolen on the eve of a coronation, a disgraced knight has three days to "
       "bring it back before the realm tears itself apart.",
       [(6, "Sir Aldric Vane"), (7, "Queen Isolde"), (2, "Magister Corvin"), (9, "Wren")], 4, 12, uhd=True),
    _m(106, "the-long-harbour", "The Long Harbour", 2022, ["Drama", "Romance"], 101, 7.7, "PG-13",
       "Some tides bring you home.",
       "A marine biologist returns to the fishing town she left at eighteen to sell her father's boat, and stays "
       "for one more season, then another.",
       [(9, "Clara Penrose"), (8, "Tom Ashby"), (5, "Agnes"), (10, "Father Penrose")], 0, 20, watched=True),
    _m(107, "quiet-signal", "Quiet Signal", 2023, ["Science Fiction", "Thriller"], 116, 8.0, "PG-13",
       "Someone answered.",
       "The night shift at a desert observatory receives a reply to a message sent forty years ago. By morning, "
       "every dish on Earth is pointed at the same patch of sky.",
       [(7, "Dr. Asha Rao"), (4, "Marcus Bell"), (3, "Yuki"), (2, "Director Hale")], 1, 26),
    _m(108, "copper-valley", "Copper Valley", 2021, ["Western"], 128, 7.2, "R",
       "The law ends where the canyon begins.",
       "A retired marshal rides into a mining town gripped by a copper baron to settle one last debt.",
       [(2, "Elias Crane"), (6, "Billy Doyle"), (9, "Rose McCall")], 2, 33),
    _m(109, "glass-orchard", "The Glass Orchard", 2022, ["Drama", "History"], 117, 7.8, "PG",
       "Everything grows in the light.",
       "In 1890s Cornwall, a young gardener is hired to save a dying glasshouse of lemon trees and the family "
       "secrets planted with them.",
       [(1, "Lady Edith Rowe"), (6, "Samuel Pike"), (5, "Mrs. Tull")], 3, 40, watched=True),
    _m(110, "midnight-ferry", "Midnight Ferry", 2020, ["Crime", "Mystery"], 103, 7.4, "R",
       "Last crossing. One passenger too many.",
       "On the last ferry of the night, a retired inspector notices a passenger who boarded but never left.",
       [(10, "Inspector Hollis"), (8, "Leon"), (3, "Ada")], 4, 48),
    _m(111, "paper-kites", "Paper Kites", 2024, ["Family", "Comedy"], 94, 7.5, "PG",
       "Let it fly.",
       "Two siblings enter the village kite festival with a kite built from their grandmother's old letters.",
       [(9, "Mum"), (4, "Grandpa Joe"), (5, "Granny May")], 0, 7),
    _m(112, "last-light-at-vega", "Last Light at Vega", 2025, ["Science Fiction", "Drama"], 133, 8.2, "PG-13",
       "Humanity's last outpost. Its first goodbye.",
       "The crew of a remote mining moon has one week to evacuate before their star goes dark.",
       [(7, "Commander Okoye"), (6, "Pilot Brennan"), (1, "Dr. Sal Ruiz"), (10, "AURA")], 1, 3, uhd=True),
    _m(113, "the-salt-road", "The Salt Road", 2019, ["Adventure", "History"], 138, 7.1, "PG-13",
       "Across the white desert lies everything.",
       "A merchant's daughter leads her family's caravan across the salt flats after her father disappears.",
       [(3, "Nadia"), (2, "Hassan"), (8, "Karim")], 2, 60),
    _m(114, "hollow-pines", "Hollow Pines", 2023, ["Horror"], 98, 6.9, "R",
       "Don't follow the light.",
       "A group of friends camping in an old-growth forest find lanterns hanging where no one could have put them.",
       [(6, "Jesse"), (9, "Kat"), (4, "Ranger Moss")], 3, 15),
    _m(115, "summer-of-tides", "Summer of Tides", 2021, ["Drama", "Comedy"], 105, 7.6, "PG-13",
       "The summer everything changed.",
       "Four friends spend one last summer surfing before college sends them in four directions.",
       [(6, "Finn"), (9, "Lou"), (8, "Rafa")], 4, 70),
    _m(116, "fieldwork", "Fieldwork", 2025, ["Drama"], 99, 7.9, "PG",
       "Some things only grow when you're patient.",
       "A botanist cataloguing a disappearing meadow forms an unlikely friendship with the farmer about to plough it.",
       [(1, "Dr. Elena Voss"), (10, "Arthur Penn")], 0, 4),
    _m(117, "orbit-of-glass", "Orbit of Glass", 2024, ["Science Fiction"], 126, 7.7, "PG-13",
       "Home is a circle.",
       "A maintenance engineer on a ring station discovers the station has been quietly changing course.",
       [(4, "Ivo Brandt"), (7, "Captain Meera Shah"), (3, "Kiri")], 1, 11),
    _m(118, "the-lantern-keeper", "The Lantern Keeper", 2022, ["Drama", "History"], 111, 8.0, "PG",
       "He kept the light. The light kept him.",
       "A lighthouse keeper on a remote rock refuses to leave as the age of automation arrives.",
       [(10, "Ewan Gale"), (5, "Martha Gale"), (6, "Young Tom")], 2, 30),
    _m(119, "asphalt-hymn", "Asphalt Hymn", 2025, ["Action", "Crime"], 109, 7.0, "R",
       "Drive like the storm is chasing you.",
       "A getaway driver with one rule takes one last job across the desert on the night of the storm of the decade.",
       [(8, "Cole"), (9, "Dana"), (2, "Mr. Sloane")], 3, 6),
    _m(120, "tinker-and-moss", "Tinker & Moss", 2024, ["Animation", "Family"], 92, 7.8, "G",
       "Small heroes. Big forest.",
       "A teapot-shaped robot and a very old turtle set out to find the source of the forest's fading glow.",
       [(5, "Moss (voice)"), (4, "Tinker (voice)"), (9, "Firefly (voice)")], 4, 8),
    _m(121, "the-understudy", "The Understudy", 2023, ["Drama"], 106, 7.5, "PG-13",
       "Tonight, the stage is hers.",
       "An understudy gets one night on stage when the star vanishes an hour before curtain.",
       [(3, "Iris Lane"), (7, "Vivian Cross"), (2, "Director Moreau")], 0, 18),
    _m(122, "frostline", "Frostline", 2022, ["Adventure", "Thriller"], 114, 7.4, "PG-13",
       "The mountain decides.",
       "Three climbers caught on a ridge by a sudden storm must choose between the summit and each other.",
       [(6, "Cal"), (1, "Anya"), (4, "Theo")], 1, 24, collection="The Iron Sparrow"),
]
# TEST ONLY (KLEX_MOCK_AV_TESTS=1): titles for the Dolby Vision Profile 7 / Atmos checks, playing the clips made by
# tools/dv-testclip/make-clips.py (copied into the media folder). Off by default, so the screenshot catalog is unchanged.
AV_TESTS = {
    # ratingKey: (title, part file, container, video attributes, audio attributes)
    "901": ("DV7 Test (MP4)", "dv7.mp4", "mp4",
            dict(DOVIProfile=7, DOVILevel=6, DOVIBLCompatID=6, DOVIBLPresent=1, DOVIELPresent=1, DOVIRPUPresent=1, DOVIPresent=1),
            dict(codec="aac", channels=1, displayTitle="English (AAC Mono)")),
    "902": ("DV7 Test (MKV)", "dv7.mkv", "mkv",
            dict(DOVIProfile=7, DOVILevel=6, DOVIBLCompatID=6, DOVIBLPresent=1, DOVIELPresent=1, DOVIRPUPresent=1, DOVIPresent=1),
            dict(codec="aac", channels=1, displayTitle="English (AAC Mono)")),
    "903": ("DV8 Test", "dv8.mp4", "mp4",
            dict(DOVIProfile=8, DOVILevel=6, DOVIBLCompatID=1, DOVIBLPresent=1, DOVIRPUPresent=1, DOVIPresent=1),
            dict(codec="aac", channels=1, displayTitle="English (AAC Mono)")),
    "904": ("Atmos Test", "dv7-truehd.mkv", "mkv",
            dict(DOVIProfile=7, DOVILevel=6, DOVIBLCompatID=6, DOVIBLPresent=1, DOVIELPresent=1, DOVIRPUPresent=1, DOVIPresent=1),
            dict(codec="truehd", channels=8, audioChannelLayout="7.1", displayTitle="English (TRUEHD 7.1)",
                 extendedDisplayTitle="English (TrueHD Atmos 7.1)")),
}
if os.environ.get("KLEX_MOCK_AV_TESTS") == "1":
    for _i, (_rk, (_title, *_)) in enumerate(AV_TESTS.items()):
        MOVIES.append(_m(int(_rk), "velvet-static", _title, 2026, ["Documentary"], 1, 7.0, "NR", "A test pattern.",
                         "TEST ONLY: a 20 second synthetic clip for the Dolby Vision / Atmos checks.",
                         [(3, "Test")], 0, _i))
        MOVIES[-1]["av"] = _rk

# TEST ONLY (KLEX_MOCK_MERGE_TESTS=1): titles that are also in the Jellyfin and Emby rigs' library
# (service/test/jellyfin/make-media.sh, same title and year), so Klex 2.7.0's merged libraries collapse them.
MERGE_TESTS = [
    ("951", "Test Pattern One", 2021, ["Documentary"], 0.4),
    ("952", "Whiskey Signal 1", 2020, ["Drama"], 0),
    ("953", "Alpha Signal 1", 2020, ["Drama"], 0),
]
if os.environ.get("KLEX_MOCK_MERGE_TESTS") == "1":
    for _i, (_rk, _title, _year, _genres, _pct) in enumerate(MERGE_TESTS):
        MOVIES.append(_m(int(_rk), "velvet-static", _title, _year, _genres, 2, 7.0, "PG", "Generated for the Klex test rig",
                         "TEST ONLY: also on the Jellyfin and Emby rigs, for the merged library checks.",
                         [(3, "Test")], 0, _i, offset_pct=_pct))

MOVIE_BY_KEY = {m["ratingKey"]: m for m in MOVIES}

# Shows: seasons of (episode title, summary, still slug or None = the show's backdrop)
SHOWS = [
    dict(ratingKey="201", slug="the-cartographers", title="The Cartographers", year=2024, genres=["Drama", "History"],
         rating=8.6, contentRating="TV-14", addedAt=NOW - 1 * 86400, epMins=52,
         tagline="Every map is a promise.",
         summary="In 1760s London, a young apprentice joins a mapmaking house racing rival nations to chart the last "
                 "unknown coasts. Every line they draw moves a border, and someone always pays for it.",
         cast=[(6, "Thomas Hale"), (1, "Eleanor Finch"), (2, "Master Abernathy"), (7, "Lady Sarai"), (10, "Admiral Crane"),
               (3, "Ming"), (4, "Captain Josiah Reed"), (9, "Kitty Abernathy")],
         director="Ines Calder",
         seasons=[
             [("The Apprentice", "Thomas arrives in London with a stolen map and no references.", "still-cartographers-s1e1"),
              ("Triangulation", "A survey of the Welsh hills goes wrong when the rival house sends its own team.", "still-cartographers-s1e2"),
              ("The Coastline", "Eleanor redraws a coast by candlelight, and finds an island that shouldn't exist.", "still-cartographers-s1e3"),
              ("Heavy Weather", "The survey ship is caught in a gale off the Lizard.", "still-cartographers-s1e4"),
              ("The Atlas", "The guild hearing turns on a single page of the great atlas.", "still-cartographers-s1e5"),
              ("True North", "Thomas crosses the mountains alone to prove the map right.", "still-cartographers-s1e6")],
             [("The Ford", "A new commission takes the house to the colonies.", "still-cartographers-s2e1"),
              ("Landfall", "The landing party reaches a coast no European map has drawn.", "still-cartographers-s2e2"),
              ("The Storm Tent", "A night of rain, a map pinned to canvas, and a confession.", "still-cartographers-s2e3"),
              ("Horizon", "Abernathy shows Thomas the last blank space on the map.", "still-cartographers-s2e4")],
         ],
         watched_through=(1, 3), offset=(1, 4, 0.37)),
    dict(ratingKey="202", slug="starling-bay", title="Starling Bay", year=2025, genres=["Animation", "Kids"],
         rating=8.1, contentRating="TV-Y", addedAt=NOW - 3 * 86400, epMins=22,
         tagline="Every day is an adventure by the sea.",
         summary="Pip the fox and Gull the seagull look after the harbour of a tiny seaside town, one muddle at a time.",
         cast=[(9, "Pip (voice)"), (4, "Gull (voice)"), (5, "Granny Kettle (voice)")], director="Rowan Teague",
         seasons=[[("The Big Splash", "Gull drops the lighthouse key in the harbour.", None),
                   ("Kite Day", "The whole town flies kites, until the wind changes.", None),
                   ("Lost Starlings", "A flock of starlings needs a new roof.", None),
                   ("The Sandcastle Contest", "Pip builds the tallest castle ever, just before high tide.", None),
                   ("Fog Horn", "A foggy morning and a horn that won't stop.", None),
                   ("Harbour Lights", "The town gets ready for the winter lantern parade.", None)]],
         watched_through=(1, 2), offset=None),
    dict(ratingKey="203", slug="small-hours", title="Small Hours", year=2023, genres=["Comedy"],
         rating=7.9, contentRating="TV-14", addedAt=NOW - 6 * 86400, epMins=24,
         tagline="Open all night. Unfortunately.",
         summary="The night staff and regulars of a 24-hour diner get each other through the small hours.",
         cast=[(9, "Dot"), (8, "Manny"), (6, "Kevin"), (5, "Mrs. Albright")], director="Felix Arden",
         seasons=[[("Graveyard Shift", "Dot's first night as manager.", None),
                   ("The Pie Incident", "Someone has been eating the display pie.", None),
                   ("Blackout", "A power cut, forty milkshakes melting.", None),
                   ("Regulars", "A regular stops coming in, and everyone worries.", None),
                   ("Sunrise", "The diner might be sold. One last night.", None)]],
         watched_through=None, offset=None),
]
# TEST ONLY (KLEX_MOCK_LONG_SHOW=1): a show with 38 seasons, for the season pickers.
if os.environ.get("KLEX_MOCK_LONG_SHOW") == "1":
    SHOWS.append(dict(SHOWS[1], ratingKey="299", title="Starling Bay Forever", year=1989, addedAt=NOW - 600,
                      seasons=[[(f"Episode {_e} of {_s}", "Pip and Gull sort out one more muddle before the tide comes in. " * 3,
                                 None) for _e in range(1, 23)] for _s in range(1, 39)],
                      watched_through=(3, 9), offset=(3, 10, 0.4)))
SHOW_BY_KEY = {s["ratingKey"]: s for s in SHOWS}

# Seerr-only titles (not on the Plex server) and the statuses Discover shows.
# Seerr media status: 1 unknown, 2 pending, 3 processing, 4 partially available, 5 available
SEERR_EXTRA = [
    dict(id=9001, mediaType="movie", slug="saltwater-kings", title="Saltwater Kings", date="2026-05-14", vote=7.8,
         status=2, genres=["Adventure", "Action"], runtime=131, tagline="The sea bows to no crown.",
         overview="A disgraced navy captain turns pirate to rescue her crew from the admiral who betrayed them.",
         cast=[(1, "Captain Anne Rook"), (4, "Admiral Thorne"), (6, "Kit")], cert="PG-13"),
    dict(id=9002, mediaType="movie", slug="the-clockmakers-daughter", title="The Clockmaker's Daughter", date="2026-02-20",
         vote=8.0, status=3, genres=["Fantasy", "Drama"], runtime=118, tagline="Time is in her hands.",
         overview="A clockmaker's daughter discovers her father's last clock can wind back a single hour.",
         cast=[(9, "Ottilie"), (10, "Master Gessner"), (8, "Lukas")], cert="PG"),
    dict(id=9003, mediaType="movie", slug="dust-of-meridian", title="Dust of Meridian", date="2027-03-05", vote=0,
         status=1, genres=["Science Fiction"], runtime=0, tagline="Two suns. One way home.",
         overview="Stranded surveyors cross a desert planet to the only beacon that still answers.",
         cast=[(7, "Commander Vale"), (4, "Okon")], cert=None),
    dict(id=9004, mediaType="movie", slug="bright-avenue", title="Bright Avenue", date="2025-10-03", vote=7.1,
         status=1, genres=["Romance", "Comedy"], runtime=102, tagline="Love is just around the corner.",
         overview="Two rival florists on the same street keep sharing the same umbrella.",
         cast=[(3, "Nora"), (8, "Sam")], cert="PG-13"),
    dict(id=9005, mediaType="tv", slug="kestrel-point", title="Kestrel Point", date="2025-09-12", vote=8.3,
         status=4, genres=["Crime", "Drama"], runtime=58, tagline="Everyone here has something to hide.",
         overview="A detective returns to the clifftop town where her sister vanished twenty years ago.",
         cast=[(5, "DI Margaret Lowe"), (2, "Reverend Hale"), (6, "Danny")], cert="TV-MA"),
    dict(id=9006, mediaType="movie", slug="hearthfall", title="Hearthfall", date="2026-10-30", vote=6.8,
         status=2, genres=["Horror"], runtime=97, tagline="Keep the fire burning.",
         overview="A family snowed in at a remote farmhouse realise something outside is waiting for the fire to go out.",
         cast=[(1, "Ruth"), (10, "Elijah"), (9, "Sarah")], cert="R"),
]

# Tautulli: people watching on Alice's server right now (invented users, no avatars).
STREAMS = [
    dict(user="Carol", key="201", season=1, episode=4, state="playing", pct=0.37, player="Living Room TV",
         platform="Android", decision="direct play", res="1080p", bw=8400),
    dict(user="Dev", key="107", state="playing", pct=0.62, player="Office PC", platform="Chrome",
         decision="transcode", res="720p", bw=4200),
    dict(user="Frank", key="120", state="paused", pct=0.18, player="Kids' Tablet", platform="Android",
         decision="direct play", res="1080p", bw=6100),
]
HISTORY_USERS = ["Alice", "Carol", "Dev", "Frank", "Carol", "Alice", "Dev", "Alice"]
