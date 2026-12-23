import { Channel, ConsumeMessage } from 'amqplib';
import { TicketSalesService } from '../ticket-sales/ticket-sales.service';
import { TicketEventMessageHandler } from './ticket-event-message-handler';

// The channel (the broker) and TicketSalesService (the database) are the two edges; both are
// faked here. Sleep is injected so retry timing is observable without waiting for it.
describe('TicketEventMessageHandler', () => {
  let ticketSalesService: jest.Mocked<
    Pick<TicketSalesService, 'recordSale' | 'recordCancellation'>
  >;
  let channel: jest.Mocked<Pick<Channel, 'ack' | 'nack'>>;
  let sleep: jest.Mock<Promise<void>, [number]>;
  let handler: TicketEventMessageHandler;

  function messageFor(routingKey: string, payload: unknown): ConsumeMessage {
    return {
      content: Buffer.from(JSON.stringify(payload)),
      fields: { routingKey },
    } as unknown as ConsumeMessage;
  }

  function handle(message: ConsumeMessage | null, isActive = () => true) {
    return handler.handle(channel, message, isActive);
  }

  beforeEach(() => {
    ticketSalesService = {
      recordSale: jest.fn().mockResolvedValue(undefined),
      recordCancellation: jest.fn().mockResolvedValue(undefined),
    };
    channel = { ack: jest.fn(), nack: jest.fn() };
    sleep = jest.fn<Promise<void>, [number]>().mockResolvedValue(undefined);
    handler = new TicketEventMessageHandler(
      ticketSalesService as unknown as TicketSalesService,
      sleep,
    );
  });

  it('records a ticket.purchased message as a sale and acks it', async () => {
    const event = { ticketId: 'ticket-1' };
    const message = messageFor('ticket.purchased', event);

    await handle(message);

    expect(ticketSalesService.recordSale).toHaveBeenCalledWith(event);
    expect(ticketSalesService.recordCancellation).not.toHaveBeenCalled();
    expect(channel.ack).toHaveBeenCalledWith(message);
    expect(channel.nack).not.toHaveBeenCalled();
  });

  it('records a ticket.cancelled message as a cancellation and acks it', async () => {
    const event = { ticketId: 'ticket-1', cancelledAt: '2026-02-01T00:00:00' };
    const message = messageFor('ticket.cancelled', event);

    await handle(message);

    expect(ticketSalesService.recordCancellation).toHaveBeenCalledWith(event);
    expect(ticketSalesService.recordSale).not.toHaveBeenCalled();
    expect(channel.ack).toHaveBeenCalledWith(message);
  });

  it('retries a failed message in place with doubling backoff until it succeeds', async () => {
    ticketSalesService.recordSale
      .mockRejectedValueOnce(new Error('connect ECONNREFUSED'))
      .mockRejectedValueOnce(new Error('connect ECONNREFUSED'))
      .mockResolvedValueOnce(undefined);
    const message = messageFor('ticket.purchased', { ticketId: 'ticket-1' });

    await handle(message);

    expect(ticketSalesService.recordSale).toHaveBeenCalledTimes(3);
    expect(sleep.mock.calls.map(([ms]) => ms)).toEqual([1_000, 2_000]);
    expect(channel.ack).toHaveBeenCalledTimes(1);
    expect(channel.nack).not.toHaveBeenCalled();
  });

  it('never gives up on a failing message, capping the delay at a minute', async () => {
    for (let i = 0; i < 9; i++) {
      ticketSalesService.recordSale.mockRejectedValueOnce(
        new Error('connect ECONNREFUSED'),
      );
    }
    const message = messageFor('ticket.purchased', { ticketId: 'ticket-1' });

    await handle(message);

    expect(sleep.mock.calls.map(([ms]) => ms)).toEqual([
      1_000, 2_000, 4_000, 8_000, 16_000, 32_000, 60_000, 60_000, 60_000,
    ]);
    expect(channel.ack).toHaveBeenCalledTimes(1);
    expect(channel.nack).not.toHaveBeenCalled();
  });

  it('stops retrying once the consumer is no longer active, leaving the message for redelivery', async () => {
    ticketSalesService.recordSale.mockRejectedValue(
      new Error('connect ECONNREFUSED'),
    );
    let active = true;
    sleep.mockImplementation(() => {
      if (sleep.mock.calls.length > 5) {
        return Promise.reject(new Error('test guard: kept retrying'));
      }
      active = false; // shutdown, or the channel closed, during the wait
      return Promise.resolve();
    });
    const message = messageFor('ticket.purchased', { ticketId: 'ticket-1' });

    await handle(message, () => active);

    expect(ticketSalesService.recordSale).toHaveBeenCalledTimes(1);
    expect(channel.ack).not.toHaveBeenCalled();
    expect(channel.nack).not.toHaveBeenCalled();
  });

  describe('dead-letters a message retrying cannot fix, without retrying it', () => {
    function expectDeadLettered(message: ConsumeMessage) {
      expect(channel.nack).toHaveBeenCalledWith(message, false, false);
      expect(channel.ack).not.toHaveBeenCalled();
      expect(sleep).not.toHaveBeenCalled();
    }

    it('when the payload is not JSON', async () => {
      const message = {
        content: Buffer.from('not json'),
        fields: { routingKey: 'ticket.purchased' },
      } as unknown as ConsumeMessage;

      await handle(message);

      expect(ticketSalesService.recordSale).not.toHaveBeenCalled();
      expectDeadLettered(message);
    });

    it('when the routing key is not a ticket event', async () => {
      const message = messageFor('ticket.refunded', { ticketId: 'ticket-1' });

      await handle(message);

      expect(ticketSalesService.recordSale).not.toHaveBeenCalled();
      expect(ticketSalesService.recordCancellation).not.toHaveBeenCalled();
      expectDeadLettered(message);
    });

    it.each([
      ['23502', 'not_null_violation'],
      ['22P02', 'invalid_text_representation'],
    ])(
      'when the database rejects the data (SQLSTATE %s, %s), even wrapped by the query builder',
      async (code) => {
        const postgresError = Object.assign(new Error('bad row'), { code });
        ticketSalesService.recordSale.mockRejectedValueOnce(
          new Error('Failed query', { cause: postgresError }),
        );
        const message = messageFor('ticket.purchased', {
          ticketId: 'ticket-1',
        });

        await handle(message);

        expect(ticketSalesService.recordSale).toHaveBeenCalledTimes(1);
        expectDeadLettered(message);
      },
    );
  });

  it('does nothing for a null message (consumer cancelled by the broker)', async () => {
    await handle(null);

    expect(ticketSalesService.recordSale).not.toHaveBeenCalled();
    expect(channel.ack).not.toHaveBeenCalled();
    expect(channel.nack).not.toHaveBeenCalled();
  });
});
