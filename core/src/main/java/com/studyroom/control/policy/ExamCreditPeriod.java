package com.studyroom.control.policy;

import com.studyroom.control.credit.api.ICreditPeriod;
import com.studyroom.control.policy.api.ExamPeriod;
import com.studyroom.control.policy.api.IExamPeriodStore;
import com.studyroom.support.CampusTime;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Optional;

/**
 * 크레딧 갱신 기간 (11/25 결정: 시험 기간마다 초기화).
 * 시험 기간 안이면 그 기간이 하나의 갱신 단위라 시작할 때 잔액이 지급량으로 채워진다.
 * 중간고사에 다 써도 기말고사에 다시 생긴다. 시험 기간 밖은 학기 단위 그대로다(선착순은 크레딧을 쓰지 않는다).
 *
 * 시험 기간의 입찰은 시작일 자리도 하루 전부터 받으므로, 갱신 단위는 시작일 하루 전 00:00부터다.
 * 전날 밤에 낸 입찰이 이미 그 시험 기간의 크레딧을 쓰고, 시작일에 한 번 더 초기화되지 않는다.
 * 앞 기간의 마지막 날이 다음 기간의 전날과 겹치면 그날이 실제로 속한 앞 기간이 우선한다.
 * 노쇼 패널티는 이것과 별개로 학기 단위로 센다.
 */
public final class ExamCreditPeriod implements ICreditPeriod {
    private final ICreditPeriod semester;
    private final IExamPeriodStore exams;

    public ExamCreditPeriod(ICreditPeriod semester, IExamPeriodStore exams) {
        this.semester = semester;
        this.exams = exams;
    }

    @Override
    public String idOf(Instant at) {
        return examAt(at).map(p -> "exam-" + p.id()).orElseGet(() -> semester.idOf(at));
    }

    @Override
    public Instant startOf(Instant at) {
        return examAt(at).map(this::firstInstant).orElseGet(() -> semester.startOf(at));
    }

    @Override
    public Instant endOf(Instant at) {
        Optional<ExamPeriod> exam = examAt(at);
        if (exam.isPresent()) return CampusTime.startOfDay(exam.get().end().plusDays(1));
        Instant end = semester.endOf(at);
        for (ExamPeriod p : exams.all()) {
            Instant s = firstInstant(p);
            if (s.isAfter(at) && s.isBefore(end)) end = s;
        }
        return end;
    }

    /** 이 기간이 실제로 시작하는 시각. 전날이 다른 기간의 날이면 그 기간이 우선이라 시작일 00:00이다. */
    private Instant firstInstant(ExamPeriod p) {
        return exams.on(p.start().minusDays(1)).isPresent() ? CampusTime.startOfDay(p.start()) : startOfEve(p);
    }

    private static Instant startOfEve(ExamPeriod p) {
        return CampusTime.startOfDay(p.start().minusDays(1));
    }

    /** 그 시각이 속한 시험 기간. 날짜가 기간 안이면 그 기간, 아니면 다음 날 시작하는 기간(전날 입찰) */
    private Optional<ExamPeriod> examAt(Instant at) {
        LocalDate day = CampusTime.dayOf(at);
        Optional<ExamPeriod> inside = exams.on(day);
        if (inside.isPresent()) return inside;
        return exams.all().stream().filter(p -> p.start().minusDays(1).equals(day)).findFirst();
    }
}
