package com.tehang.common.utility.event.publish.eventrecord

import com.tehang.common.TestSpecification
import com.tehang.common.utility.event.DefaultEvent
import com.tehang.common.utility.event.cleanup.MessageRecordCleanupJdbcRepository
import com.tehang.common.utility.time.BjTime
import org.joda.time.DateTimeUtils
import org.springframework.dao.DuplicateKeyException
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.jdbc.datasource.SingleConnectionDataSource

class DomainEventRecordJdbcRepositorySpec extends TestSpecification {

  NamedParameterJdbcTemplate jdbcTemplate = Mock(NamedParameterJdbcTemplate)
  DomainEventRecordJdbcRepository repository = new DomainEventRecordJdbcRepository(jdbcTemplate)

  def "addOnce插入成功时返回true"() {
    given:
    def record = DomainEventRecord.create(new DefaultEvent('FlightBookingCompleted'), null, 'GID-test')

    when:
    boolean result = repository.addOnce(record)

    then:
    1 * jdbcTemplate.update(_ as String, { Map params ->
      params.event_key == record.eventKey &&
          params.event_type == record.eventType &&
          params.publisher == 'GID-test'
    }) >> 1
    result
  }

  def "addOnce遇到唯一键冲突时返回false"() {
    given:
    def record = DomainEventRecord.create(new DefaultEvent('FlightBookingCompleted'), null, 'GID-test')

    when:
    boolean result = repository.addOnce(record)

    then:
    1 * jdbcTemplate.update(_ as String, _ as Map) >> { throw new DuplicateKeyException('duplicated') }
    !result
  }

  def "add遇到唯一键冲突时继续抛出异常"() {
    given:
    def record = DomainEventRecord.create(new DefaultEvent('FlightBookingCompleted'), null, 'GID-test')

    when:
    repository.add(record)

    then:
    1 * jdbcTemplate.update(_ as String, _ as Map) >> { throw new DuplicateKeyException('duplicated') }
    thrown(DuplicateKeyException)
  }
  def "发送窗口按毫秒筛选待发送记录，远期记录进入窗口前不计入超期告警"() {
    given:
    def now = BjTime.parse('2026-12-28 10:00:00.123')
    DateTimeUtils.setCurrentMillisFixed(now.innerTime.millis)
    def source = new SingleConnectionDataSource('jdbc:h2:mem:;MODE=MySQL', 'sa', '', true)
    def jdbc = new NamedParameterJdbcTemplate(source)
    def records = new DomainEventRecordJdbcRepository(jdbc)
    def cleanupRepo = new MessageRecordCleanupJdbcRepository(jdbc)
    jdbc.jdbcOperations.execute('''create table domain_event_record (
      id varchar(50) primary key, event_key varchar(100), event_type varchar(100), topic varchar(30),
      publisher varchar(200), start_deliver_time varchar(23), trace_id varchar(200), body text,
      status varchar(30), publish_time varchar(23), count int, create_time varchar(23), update_time varchar(23)
    )''')
    def cutoff = now.plusDays(6)
    def justOutside = BjTime.parse('2027-01-03 10:00:00.124')
    def farFuture = now.plusDays(90)
    def add = { String key, BjTime time, DomainEventSendStatus status, int seq ->
      def event = new DefaultEvent('BookingExpired')
      event.key = key
      def record = DomainEventRecord.create(event, time, 'GID-test')
      record.status = status
      record.createTime = now.minusMonths(4).plusSeconds(seq)
      records.add(record)
    }
    add('boundary', cutoff, DomainEventSendStatus.WaitSend, 3)
    add('overdue', now.minusDays(1), DomainEventSendStatus.WaitSend, 1)
    add('immediate', null, DomainEventSendStatus.WaitSend, 2)
    add('outside', justOutside, DomainEventSendStatus.WaitSend, 4)
    add('future', farFuture, DomainEventSendStatus.WaitSend, 5)
    add('success', null, DomainEventSendStatus.SendSuccess, 6)
    add('failed', cutoff, DomainEventSendStatus.SendFailed, 7)

    expect:
    records.findAllByWaitSend()*.eventKey == ['overdue', 'immediate', 'boundary', 'outside', 'future']
    cleanupRepo.countExpiredWaitSendRecords(now.minusMonths(3)) == 5

    when:
    cleanupRepo.maxAdvanceDays = 6
    def ready = records.findReadyToSend(cutoff)

    then:
    ready*.eventKey == ['overdue', 'immediate', 'boundary']
    ready*.startDeliverTime == [now.minusDays(1), null, cutoff]
    cleanupRepo.countExpiredWaitSendRecords(now.minusMonths(3)) == 3
    records.findReadyToSend(justOutside)*.eventKey == ['overdue', 'immediate', 'boundary', 'outside']
    records.findReadyToSend(farFuture).last().eventKey == 'future'
    records.findReadyToSend(farFuture).last().count == 0

    cleanup:
    DateTimeUtils.setCurrentMillisSystem()
    source?.destroy()
  }
}
