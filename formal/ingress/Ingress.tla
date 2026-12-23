---------------------------- MODULE Ingress ----------------------------
EXTENDS Naturals

CONSTANTS VolatileMapping, EarlyComplete, MaxCrashes

\* 固定单聊、发送者。事件编号代表 serverMsgId，1、2 同内容重试，3 与它们冲突。
Events == 1..4
Workers == 1..2
Done == 3
Id(e) == IF e = 4 THEN "B" ELSE "A"
Fingerprint(e) == IF e = 3 THEN "y" ELSE "x"
Row(e, s) == [id |-> Id(e), fp |-> Fingerprint(e), server |-> e, seq |-> s]
Idle == [event |-> 0, phase |-> "idle", snapshot |-> Row(0, 0)]
EmptyInbox == [e \in Events |-> 0]

VARIABLES pending, inbox, worker, history, mapping, high, published,
          crashes, faults
vars == <<pending, inbox, worker, history, mapping, high, published,
          crashes, faults>>

\* 从四条 INGRESS 均已受理开始。pending 表示仍可重放的 Broker 记录。
Init ==
    /\ pending = Events
    /\ inbox = EmptyInbox
    /\ worker = [w \in Workers |-> Idle]
    /\ history = {}
    /\ mapping = {}
    /\ high = 0
    /\ published = {}
    /\ crashes = 0
    /\ faults = {"redis", "expire", "rollback"}

Claim(w, e) ==
    /\ worker[w] = Idle
    /\ e \in pending
    /\ inbox[e] = 0
    /\ worker' = [worker EXCEPT ![w] = [Idle EXCEPT !.event = e, !.phase = "claimed"]]
    /\ inbox' = [inbox EXCEPT ![e] = w]
    /\ UNCHANGED <<pending, history, mapping, high, published, crashes, faults>>

\* 锁内查重、分号、写入构成一次原子提交。指纹冲突只隔离当前事件。
Commit(w) ==
    LET e == worker[w].event
        matches == {r \in mapping : r.id = Id(e)}
        fresh == matches = {}
        row == IF fresh THEN Row(e, high + 1) ELSE CHOOSE r \in matches : TRUE
    IN /\ worker[w].phase = "claimed"
       /\ IF row.fp # Fingerprint(e)
          THEN /\ pending' = pending \ {e}
               /\ worker' = [worker EXCEPT ![w] = Idle]
               /\ inbox' = [inbox EXCEPT ![e] = IF @ = w THEN 0 ELSE @]
               /\ UNCHANGED <<history, mapping, high>>
          ELSE /\ history' = history \cup {row}
               /\ mapping' = mapping \cup {row}
               /\ high' = IF fresh THEN high + 1 ELSE high
               /\ worker' = [worker EXCEPT ![w].phase = "committed", ![w].snapshot = row]
               /\ UNCHANGED <<pending, inbox>>
       /\ UNCHANGED <<published, crashes, faults>>

Publish(w) ==
    /\ worker[w].phase = "committed"
    /\ published' = published \cup {worker[w].snapshot}
    /\ worker' = [worker EXCEPT ![w].phase = "published"]
    /\ UNCHANGED <<pending, inbox, history, mapping, high, crashes, faults>>

\* 过期持有者可重复发布，但不能代替新持有者完成消费。
Complete(w) ==
    LET e == worker[w].event
    IN /\ worker[w].phase \in (IF EarlyComplete THEN {"published", "committed"} ELSE {"published"})
       /\ IF inbox[e] = w
          THEN /\ inbox' = [inbox EXCEPT ![e] = Done]
               /\ pending' = pending \ {e}
          ELSE UNCHANGED <<pending, inbox>>
       /\ worker' = [worker EXCEPT ![w] = Idle]
       /\ UNCHANGED <<history, mapping, high, published, crashes, faults>>

\* 崩溃遗留租约，其释放由 Expire 负责。回滚立即释放本次持有的租约。
Abort(w, crash) ==
    LET e == worker[w].event
    IN /\ worker[w] # Idle
       /\ IF crash
          THEN /\ crashes < MaxCrashes
               /\ crashes' = crashes + 1
               /\ UNCHANGED <<inbox, faults>>
          ELSE /\ "rollback" \in faults
               /\ worker[w].phase = "claimed"
               /\ faults' = faults \ {"rollback"}
               /\ inbox' = [inbox EXCEPT ![e] = IF @ = w THEN 0 ELSE @]
               /\ UNCHANGED crashes
       /\ worker' = [worker EXCEPT ![w] = Idle]
       /\ UNCHANGED <<pending, history, mapping, high, published>>

Expire(e) ==
    LET w == inbox[e]
    IN /\ w \in Workers
       /\ IF worker[w].event = e
          THEN /\ "expire" \in faults
               /\ faults' = faults \ {"expire"}
          ELSE UNCHANGED faults
       /\ inbox' = [inbox EXCEPT ![e] = 0]
       /\ UNCHANGED <<pending, worker, history, mapping, high, published, crashes>>

RedisLoss ==
    /\ "redis" \in faults
    /\ faults' = faults \ {"redis"}
    /\ inbox' = EmptyInbox
    /\ mapping' = IF VolatileMapping THEN {} ELSE mapping
    /\ UNCHANGED <<pending, worker, history, high, published, crashes>>

Progress ==
    \/ \E w \in Workers :
          \/ \E e \in Events : Claim(w, e)
          \/ Commit(w)
          \/ Publish(w)
          \/ Complete(w)
    \/ \E e \in Events : Expire(e)

Next ==
    \/ Progress
    \/ RedisLoss
    \/ \E w \in Workers : \E crash \in BOOLEAN : Abort(w, crash)
    \/ /\ pending = {}
       /\ \A w \in Workers : worker[w] = Idle
       /\ UNCHANGED vars

Spec == Init /\ [][Next]_vars /\ WF_vars(Progress)

UniqueSeq == \A a,b \in history : a.seq = b.seq => a = b
UniqueIdentity == \A a,b \in history : a.id = b.id => a = b
MappingConsistent == mapping = history
CommittedBound == \A r \in history : r.seq \in 1..high
ReplayStable ==
    \A w \in Workers :
        LET x == worker[w]
        IN x.snapshot.seq # 0 =>
            /\ x.snapshot \in history
            /\ x.snapshot.id = Id(x.event)
            /\ x.snapshot.fp = Fingerprint(x.event)
PublishAfterCommit == published \subseteq history
CompleteAfterPublish ==
    \A e \in Events : inbox[e] = Done =>
        \E r \in published : r.id = Id(e) /\ r.fp = Fingerprint(e)
ConflictCannotOverwrite == [][history \subseteq history' /\ high <= high']_vars
EventuallyPublished == <>[](history = published /\ pending = {})
=============================================================================
