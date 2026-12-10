"""Desk-style English rule texts (Rule Language §1.7) with their compiled meaning (§1.1).

Every text is fixed (thresholds included) so identical texts are reused across nights and compile once.
Each entry: (key, english, when, then, stop). Keys are stable labels for FINDINGS.md.
"""

T = True
F = False


def L(fact, op, value=None):
    return {"fact": fact, "op": op, "value": value}


def ALL(*c):
    return {"all": list(c)}


def ANY(*c):
    return {"any": list(c)}


def NOT(c):
    return {"not": c}


def THEN(decision, reason, freeze=False):
    return {"decision": decision, "reason": reason, "freeze": freeze}


OUT = "outgoing payments (transfers, MFS cash-outs, card payments or bill payments)"

BANK = [
    ("out10", f"If the number of {OUT} from the same account in the 10 minutes before this one is 2 or more, "
              "hold it for the analysts as mule activity, and keep checking the rest.",
     L("f.out_count_10m", "gte", 2), THEN("HOLD", "MULE_ACTIVITY"), F),
    ("cardcnt5", "Decline it as card testing when the same card was already used for at least 3 card payments in the "
                 "5 minutes before this one; don't check any further rules.",
     L("f.card_cnt_5m", "gte", 3), THEN("DECLINE", "CARD_TESTING"), T),
    ("cardgrp", "Hold it for the analysts as card testing when any one of these is true: the same card made 2 or more "
                "card payments in the 10 minutes before this one; the same card made at least 3 card payments in the "
                "15 minutes before this one; the same card made 4 or more card payments in the 30 minutes before this "
                "one. Keep checking the rest.",
     ANY(L("f.card_count_10m", "gte", 2), L("f.card_txn_15m", "gte", 3), L("f.card_30m", "gte", 4)),
     THEN("HOLD", "CARD_TESTING"), F),
    ("smallcard", "If the same card made 2 or more card payments of 100 Taka or less in the 10 minutes before this "
                  "one, and the amount is more than 5000, decline it as card testing, freeze the account, and don't "
                  "check any further rules.",
     ALL(L("f.small_card_10m", "gte", 2), L("event.amount", "gt", 5000)), THEN("DECLINE", "CARD_TESTING", T), T),
    ("cardmax30", "Hold it for the analysts as card testing if the largest amount among the earlier card payments of "
                  "the same card in the 30 minutes before this one, not counting this payment, is 100 or less, and "
                  "this payment's amount is 5000 or more. Keep checking the rest.",
     ALL(L("f.card_max_30m", "lte", 100), L("event.amount", "gte", 5000)), THEN("HOLD", "CARD_TESTING"), F),
    ("cardmax120", "If the largest card payment amount on the same card in the 120 minutes before this one, counting "
                   "this payment too, is at least 20000, hold it for the analysts with no fraud reason, and keep "
                   "checking the rest.",
     L("f.card_max_120m", "gte", 20000), THEN("HOLD", "NONE"), F),
    ("agents90", "If the same account's MFS cash-outs went through 2 or more different agents in the 90 minutes "
                 "before this one, counting this cash-out too, hold it for the analysts as mule activity and keep "
                 "checking the rest.",
     L("f.agents_90m", "gte", 2), THEN("HOLD", "MULE_ACTIVITY"), F),
    ("cashgrp", "Decline it as mule activity when either the same customer made 3 or more MFS cash-outs in the 60 "
                "minutes before this one, or the same account made at least 2 MFS cash-outs in the 10 minutes before "
                "this one. Don't check any further rules.",
     ANY(L("f.cash_count_60m", "gte", 3), L("f.cashouts_10m", "gte", 2)), THEN("DECLINE", "MULE_ACTIVITY"), T),
    ("cashmax45", "If the largest MFS cash-out from the same account in the 45 minutes before this one is 10000 Taka "
                  "or more, and whether this was made in the customer's home city or district is false, hold it for "
                  "the analysts as a social engineering scam, and keep checking the rest.",
     ALL(L("f.cash_max_45m", "gte", 10000), L("txn.geo_is_home", "eq", False)),
     THEN("HOLD", "SOCIAL_ENGINEERING_SCAM"), F),
    ("bills20", "If the same account already made 2 or more bill payments in the 20 minutes before this one, hold it "
                "for the analysts as an account takeover, and keep checking the rest.",
     L("f.bills_20m", "gte", 2), THEN("HOLD", "ACCOUNT_TAKEOVER"), F),
    ("senders15", "Hold it for the analysts as mule activity, and keep checking the rest, when the number of different "
                  "sending accounts among transfers to the same payee account in the 15 minutes before this one, "
                  "counting this transfer too, is 3 or more.",
     L("f.senders_15m", "gte", 3), THEN("HOLD", "MULE_ACTIVITY"), F),
    ("payers60", "If at least 2 different accounts sent transfers to the same payee account in the 60 minutes before "
                 "this one, not counting this transfer, decline it as mule activity and don't check any further "
                 "rules.",
     L("f.payers_60m", "gte", 2), THEN("DECLINE", "MULE_ACTIVITY"), T),
    ("cpgrp", "Hold it for the analysts as mule activity and keep checking the rest when either the number of "
              "different accounts that sent transfers to the same payee account in the 60 minutes before this one, "
              "counting this transfer too, is 3 or more, or the number of different accounts that sent transfers to "
              "the same payee account in the 30 minutes before this one, counting this transfer too, is 2 or more.",
     ANY(L("f.senders_to_cp_60m", "gte", 3), L("f.cp_senders_30m", "gte", 2)), THEN("HOLD", "MULE_ACTIVITY"), F),
    ("custamt", "If the total amount of the same customer's earlier transfers and logins in the 60 minutes before "
                "this one is more than 30000 Taka, hold it for the analysts as an account takeover and keep checking "
                "the rest.",
     L("f.cust_amt_60m", "gt", 30000), THEN("HOLD", "ACCOUNT_TAKEOVER"), F),
    ("devbig", "Decline it as an account takeover and freeze the account when both the same device made 2 or more "
               "transfers or MFS cash-outs of at least 10000 Taka each in the 60 minutes before this one, and the "
               "same device had at least 1 failed login in the 30 minutes before this one. Don't check any further "
               "rules.",
     ALL(L("f.dev_big_60m", "gte", 2), L("f.dev_fail_30m", "gte", 1)), THEN("DECLINE", "ACCOUNT_TAKEOVER", T), T),
    ("devpeople", "If either the same device was used by 2 or more different customers for logins or transfers in the "
                  "60 minutes before this one, or the same customer logged in from at least 2 different devices in "
                  "the 60 minutes before this one, hold it for the analysts as an account takeover, and keep checking "
                  "the rest.",
     ANY(L("f.dev_people_60m", "gte", 2), L("f.devices_60m", "gte", 2)), THEN("HOLD", "ACCOUNT_TAKEOVER"), F),
    ("failed25", "If the customer failed to log in 2 or more times in the 25 minutes before this one, hold it for the "
                 "analysts as an account takeover and keep checking the rest.",
     L("f.failed_25m", "gte", 2), THEN("HOLD", "ACCOUNT_TAKEOVER"), F),
    ("failedgrp", "Hold it for the analysts as an account takeover, and keep checking the rest, when any one of these "
                  "is true: the customer failed to log in at least 3 times in the 20 minutes before this one; the "
                  "customer failed to log in at least 3 times in the 30 minutes before this one; the customer failed "
                  "to log in 4 or more times in the 60 minutes before this one.",
     ANY(L("f.failed_logins_20m", "gte", 3), L("f.failed_logins_30m", "gte", 3), L("f.failed_logins_60m", "gte", 4)),
     THEN("HOLD", "ACCOUNT_TAKEOVER"), F),
    ("failed45", "Hold it for the analysts as an account takeover when the customer has failed to log in 2 or more "
                 "times in the 45 minutes before this event, and keep checking the rest.",
     L("f.failed_logins_45m", "gte", 2), THEN("HOLD", "ACCOUNT_TAKEOVER"), F),
    ("failed15_undef", "If the customer failed to log in 2 or more times in the 15 minutes before this one, decline it "
                       "as an account takeover and don't check any further rules.",
     L("f.failed_logins_15m", "gte", 2), THEN("DECLINE", "ACCOUNT_TAKEOVER"), T),
    ("riskscore_undef", "Decline it as a social engineering scam when the customer's risk score is 80 or more, and "
                        "don't check any further rules.",
     L("f.risk_score", "gte", 80), THEN("DECLINE", "SOCIAL_ENGINEERING_SCAM"), T),
    ("lastmemo", "If the memo of the same account's latest earlier transfer contains any of these, ignoring case: "
                 "\"invest\", \"bonus\", \"লটারি\", decline it as a social engineering scam and don't check any "
                 "further rules.",
     L("f.last_memo", "contains_any", ["invest", "bonus", "লটারি"]), THEN("DECLINE", "SOCIAL_ENGINEERING_SCAM"), T),
    ("lastoutmemo", "Hold it for the analysts as a social engineering scam and keep checking the rest when both the "
                    "memo of the same account's latest earlier transfer or MFS cash-out is missing or null, and this "
                    "event's memo contains any of these, ignoring case: \"taka pathao\", \"URGENT\", \"টাকা\".",
     ALL(L("f.last_out_memo", "is_missing", None), L("event.memo", "contains_any", ["taka pathao", "URGENT", "টাকা"])),
     THEN("HOLD", "SOCIAL_ENGINEERING_SCAM"), F),
    ("reset", "If the customer's latest password reset was done by the method \"CALL_CENTER\" and that password reset "
              "was 30 minutes ago or less, hold it for the analysts as an account takeover and keep checking the "
              "rest.",
     ALL(L("f.last_reset_method", "eq", "CALL_CENTER"), L("f.mins_since_reset", "lte", 30)),
     THEN("HOLD", "ACCOUNT_TAKEOVER"), F),
    ("newdev", "Hold it for the analysts as an account takeover, and keep checking the rest, if the customer's latest "
               "device change was 20 minutes ago or less and the new device of that latest device change is one of "
               "\"D-n1\", \"D-n2\".",
     ALL(L("f.mins_since_device_change", "lte", 20), L("f.new_device", "in", ["D-n1", "D-n2"])),
     THEN("HOLD", "ACCOUNT_TAKEOVER"), F),
    ("failthenlogin", "If the customer's latest failed login was 10 minutes ago or less and their latest successful "
                      "login was more than 30 minutes ago, decline it as an account takeover and keep checking the "
                      "rest.",
     ALL(L("f.mins_since_fail", "lte", 10), L("f.mins_since_login", "gt", 30)), THEN("DECLINE", "ACCOUNT_TAKEOVER"), F),
    ("sinceout", "If the same account's latest outgoing payment (a transfer, MFS cash-out, card payment or bill "
                 "payment) was less than 2 minutes before this one, hold it for the analysts as mule activity and "
                 "keep checking the rest.",
     L("f.mins_since_out", "lt", 2), THEN("HOLD", "MULE_ACTIVITY"), F),
    ("outcnt60", f"If the same account made 5 or more {OUT} in the 60 minutes before this one, decline it as mule "
                 "activity, freeze the account, and don't check any further rules.",
     L("f.out_cnt_60m", "gte", 5), THEN("DECLINE", "MULE_ACTIVITY", T), T),
    ("outcntgrp", f"Hold it for the analysts as mule activity and keep checking the rest if any one of these is true: "
                  f"the same account made 3 or more {OUT} in the 15 minutes before this one; the same account made 4 "
                  f"or more {OUT} in the 20 minutes before this one; the same account made 4 or more {OUT} in the 25 "
                  f"minutes before this one; the same account made 5 or more {OUT} in the 30 minutes before this one.",
     ANY(L("f.out_count_15m", "gte", 3), L("f.out_count_20m", "gte", 4), L("f.out_count_25m", "gte", 4),
         L("f.out_count_30m", "gte", 5)), THEN("HOLD", "MULE_ACTIVITY"), F),
    ("newsum90", "If the total amount the same account sent in transfers to payees the customer had never paid before, "
                 "in the 90 minutes before this one, not counting this one, is 40000 Taka or more, hold it for the "
                 "analysts as a social engineering scam and keep checking the rest.",
     L("f.out_new_sum_90m", "gte", 40000), THEN("HOLD", "SOCIAL_ENGINEERING_SCAM"), F),
    ("suminc30", f"Decline it as an account takeover and don't check any further rules if the total amount of {OUT} "
                 "from the same account in the 30 minutes before this one, counting this payment too, is more than "
                 "60000 Taka.",
     L("f.out_sum_30m_inc", "gt", 60000), THEN("DECLINE", "ACCOUNT_TAKEOVER"), T),
    ("sumgrp", f"Hold it for the analysts as mule activity and keep checking the rest when any one of these is true: "
               f"the total amount of {OUT} from the same account in the 15 minutes before this one, not counting this "
               f"payment, is 20000 Taka or more; the total amount of {OUT} from the same account in the 30 minutes "
               f"before this one, not counting this payment, is at least 30000 Taka; the total amount of {OUT} from "
               f"the same account in the 60 minutes before this one, not counting this payment, is at least 50000 "
               f"Taka; the total amount of {OUT} from the same account in the 90 minutes before this one, not "
               f"counting this payment, is 70000 Taka or more.",
     ANY(L("f.out_sum_15m", "gte", 20000), L("f.out_sum_30m", "gte", 30000), L("f.out_sum_60m", "gte", 50000),
         L("f.out_sum_90m", "gte", 70000)), THEN("HOLD", "MULE_ACTIVITY"), F),
    ("trmax60", "If the largest earlier transfer amount from the same account in the 60 minutes before this one is at "
                "least 20000 Taka and the amount is 20000 Taka or more, hold it for the analysts as mule activity "
                "and keep checking the rest.",
     ALL(L("f.tr_max_60m", "gte", 20000), L("event.amount", "gte", 20000)), THEN("HOLD", "MULE_ACTIVITY"), F),
    ("fraudpayee", "If the bank's analysts have confirmed the payee as a fraudster, decline it as a social engineering "
                   "scam, freeze the account, and don't check any further rules.",
     L("counterparty.confirmed_fraud", "eq", True), THEN("DECLINE", "SOCIAL_ENGINEERING_SCAM", T), T),
    ("benefnew", "Hold it for the analysts as a social engineering scam, and keep checking the rest, when three things "
                 "come together: it's a transfer to a payee this customer has never paid before, this customer added "
                 "that payee as a beneficiary 30 minutes ago or less, and the amount is at least 300 percent of the "
                 "customer's average monthly outgoing amount.",
     ALL(L("counterparty.is_new", "eq", True), L("counterparty.mins_since_beneficiary_add", "lte", 30),
         L("txn.amount_pct_of_monthly_avg", "gte", 300)), THEN("HOLD", "SOCIAL_ENGINEERING_SCAM"), F),
    ("firstseen", "If the customer first paid this payee 2 days ago or less, and what the customer could still spend "
                  "from the account just before this event is less than 30000 Taka, hold it for the analysts as a "
                  "social engineering scam and keep checking the rest.",
     ALL(L("counterparty.first_seen_days", "lte", 2), L("account.balance", "lt", 30000)),
     THEN("HOLD", "SOCIAL_ENGINEERING_SCAM"), F),
    ("nightelderly", "If the hour a clock in Dhaka showed when it happened is one of 0, 1, 2, 3, and the customer's "
                     "segment is elderly, hold it for the analysts as a social engineering scam and keep checking "
                     "the rest.",
     ALL(L("txn.hour", "in", [0, 1, 2, 3]), L("event.customer.segment", "eq", "ELDERLY")),
     THEN("HOLD", "SOCIAL_ENGINEERING_SCAM"), F),
    ("dormant", "Decline it as a dormant reactivation and don't check any further rules when the customer was last "
                "active 180 days or more before tonight and the amount is at least 200 percent of their average "
                "monthly outgoing amount.",
     ALL(L("event.customer.last_active_days", "gte", 180), L("txn.amount_pct_of_monthly_avg", "gte", 200)),
     THEN("DECLINE", "DORMANT_REACTIVATION"), T),
    ("rtgsnot", "If it's sent by RTGS and it is not the case that either the customer is aged 60 or more or the "
                "customer's segment is business, hold it for the analysts as a social engineering scam, and keep "
                "checking the rest.",
     ALL(L("event.rail", "eq", "RTGS"), NOT(ANY(L("event.customer.age_band", "eq", "60+"),
                                                L("event.customer.segment", "eq", "BUSINESS")))),
     THEN("HOLD", "SOCIAL_ENGINEERING_SCAM"), F),
    ("isnew_num1", "If whether the payee is new equals the number 1, decline it as mule activity and don't check any "
                   "further rules.",
     L("counterparty.is_new", "eq", 1), THEN("DECLINE", "MULE_ACTIVITY"), T),
    ("amount_str", "Decline it as card testing, and don't check any further rules, if the amount equals the string "
                   "\"7000\".",
     L("event.amount", "eq", "7000"), THEN("DECLINE", "CARD_TESTING"), T),
    ("memomissing", "If the memo is missing or null and it's a transfer to a payee they have never paid before, hold "
                    "it for the analysts as a social engineering scam and keep checking the rest.",
     ALL(L("event.memo", "is_missing", None), L("counterparty.is_new", "eq", True)),
     THEN("HOLD", "SOCIAL_ENGINEERING_SCAM"), F),
    ("foreignonline", "Hold it for the analysts as card testing and keep checking the rest when the merchant's country "
                      "is none of these: \"BD\", and the card was used online.",
     ALL(L("event.merchant.country", "not_in", ["BD"]), L("event.entry_mode", "eq", "ONLINE")),
     THEN("HOLD", "CARD_TESTING"), F),
    ("emptyall", "Approve it with no fraud reason when all of an empty list of conditions are met, which is always "
                 "true, and keep checking the rest.",
     ALL(), THEN("APPROVE", "NONE"), F),
    ("emptyin", "If the bill's category is one of an empty list of values, which is never true, decline it as mule "
                "activity and don't check any further rules.",
     L("event.biller_category", "in", []), THEN("DECLINE", "MULE_ACTIVITY"), T),
    ("railneq", "If the transfer rail is something other than INTERNAL and the amount is more than 50000 Taka, hold "
                "it for the analysts with no fraud reason, and keep checking the rest.",
     ALL(L("event.rail", "neq", "INTERNAL"), L("event.amount", "gt", 50000)), THEN("HOLD", "NONE"), F),
    ("simswap", "Decline it as an account takeover, freeze the account, and don't check any further rules, if the "
                "customer's SIM was swapped 60 minutes ago or less and the amount is 20000 Taka or more.",
     ALL(L("f.mins_since_sim_swap", "lte", 60), L("event.amount", "gte", 20000)),
     THEN("DECLINE", "ACCOUNT_TAKEOVER", T), T),
    ("homegeo", "If whether this was made in the customer's home city or district is true and the amount is less "
                "than 1000 Taka, approve it with no fraud reason and don't check any further rules.",
     ALL(L("txn.geo_is_home", "eq", True), L("event.amount", "lt", 1000)), THEN("APPROVE", "NONE"), T),
]

BY_KEY = {b[0]: b for b in BANK}
assert len(BY_KEY) == len(BANK)


def facts_of(c, out=None):
    out = [] if out is None else out
    if "all" in c or "any" in c:
        for x in c.get("all", c.get("any")):
            facts_of(x, out)
    elif "not" in c:
        facts_of(c["not"], out)
    else:
        out.append(c["fact"])
    return out
